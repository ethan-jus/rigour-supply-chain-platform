package com.rigour.sales.domain;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Versioned CAM++ matching; similarity is not a probability or a visit verdict. */
public final class VoiceIdentity {
    private static final double SAME_VISIT_VOICE = 0.65;
    private static final double DIRECT_MATCH = 0.65;
    private static final double VISIT_VOICE_MARGIN = 0.10;
    private VoiceIdentity() {}
    public interface Observation {
        int id();
        List<Double> embedding();
        List<List<Double>> samples();
    }

    public static Map<Integer,Integer> matchVisit(List<? extends Observation> voices, List<List<Double>> registry) {
        var usable = voices.stream().filter(v -> valid(v.embedding())).toList();
        var candidates = new HashMap<Integer,Integer>();
        var potential = new HashMap<Integer,Integer>();
        for (var voice : usable) {
            var group = rank(voice.embedding(), registry);
            if (group.canUseTurns()) potential.put(voice.id(), group.index());
            var employee = match(voice.embedding(), voice.samples(), registry, group);
            if (employee != null) candidates.put(voice.id(), employee);
        }
        var confirmed = new HashMap<Integer,Integer>();
        for (var voice : usable) {
            var employee = candidates.get(voice.id());
            if (employee == null) continue;
            var distinct = usable.stream().filter(v -> v.id() != voice.id()
                    && similarity(voice.embedding(), v.embedding()) < SAME_VISIT_VOICE).toList();
            // Two acoustically different people in this visit cannot both be the same employee.
            if (distinct.stream().anyMatch(v -> employee.equals(candidates.get(v.id())))) continue;
            // A second voice can be a close rival even if it lacks two turns for its own name match.
            var reference = registry.get(employee);
            double score = similarity(voice.embedding(), reference);
            if (score < DIRECT_MATCH && distinct.stream().anyMatch(v -> employee.equals(potential.get(v.id()))
                    && score - similarity(v.embedding(), reference) < VISIT_VOICE_MARGIN)) continue;
            // In a monologue, a pooled borderline score has no other local voice for contrast.
            if (distinct.isEmpty() && !voice.samples().isEmpty()
                    && voice.samples().stream().noneMatch(turn -> employee.equals(match(turn, registry)))) continue;
            confirmed.put(voice.id(), employee);
        }
        return confirmed;
    }
    /** Repeated similar fragments can support a tentative label, never an automatic identity. */
    public static Map<Integer,Integer> possibleVisitMatches(List<? extends Observation> voices,
            List<List<Double>> registry, Map<Integer,Integer> confirmed) {
        // A single clustered voice may have two independent registry-supported turns
        // without an individually strong enough turn to confirm the employee's name.
        if (voices.size() == 1 && confirmed.isEmpty()) {
            var voice = voices.getFirst();
            if (valid(voice.embedding())) {
                var group = rank(voice.embedding(), registry);
                if (supportedByTwoTurns(voice.embedding(), voice.samples(), registry, group))
                    return Map.of(voice.id(), group.index());
            }
        }
        var supported = new HashMap<Integer,Integer>();
        for (var voice : voices) {
            if (!valid(voice.embedding()) || voice.samples() == null) continue;
            var group = rank(voice.embedding(), registry);
            if (group.candidates() < 2 || !group.confident(0.45, 0.12)) continue;
            if (voice.samples().stream().filter(VoiceIdentity::valid).map(s -> rank(s, registry))
                    .anyMatch(s -> s.index() == group.index() && s.confident(0.40, 0.08)))
                supported.put(voice.id(), group.index());
        }
        var possible = new HashMap<Integer,Integer>();
        for (var voice : voices) {
            Integer person = supported.get(voice.id());
            if (person == null || confirmed.containsKey(voice.id())) continue;
            var peers = voices.stream().filter(v -> person.equals(supported.get(v.id()))).toList();
            // Independent matching groups which disagree acoustically are ambiguous, even for tentative labels.
            if (peers.size() < 3 || peers.stream().anyMatch(v ->
                    similarity(voice.embedding(), v.embedding()) < SAME_VISIT_VOICE)) continue;
            var independent = new java.util.ArrayList<Observation>();
            for (var peer : peers) {
                if (independent.stream().noneMatch(other -> similarity(peer.embedding(),other.embedding()) >= 0.995))
                    independent.add(peer);
            }
            if (independent.size() < 3) continue;
            if (voices.stream().anyMatch(v -> person.equals(confirmed.get(v.id()))
                    && similarity(voice.embedding(), v.embedding()) < SAME_VISIT_VOICE)) continue;
            possible.put(voice.id(), person);
        }
        return possible;
    }

    public static boolean valid(List<Double> vector) {
        if(vector==null || vector.size()!=192 || vector.stream().anyMatch(v->v==null||!Double.isFinite(v)))return false;
        return Math.abs(vector.stream().mapToDouble(v->v*v).sum()-1)<0.05;
    }
    public static Integer match(List<Double> voice, List<List<Double>> registry) {
        return match(voice, List.of(), registry);
    }

    public static Integer match(List<Double> voice, List<List<Double>> samples, List<List<Double>> registry) {
        if (!valid(voice)) return null;
        return match(voice, samples, registry, rank(voice, registry));
    }

    private static Integer match(List<Double> voice, List<List<Double>> samples, List<List<Double>> registry, Ranking group) {
        if (group.confident(DIRECT_MATCH, 0.15)) return group.index();
        return supportedByTwoTurns(voice, samples, registry, group) ? group.index() : null;
    }

    private static boolean supportedByTwoTurns(List<Double> voice, List<List<Double>> samples,
            List<List<Double>> registry, Ranking group) {
        // Across microphones a single borderline score cannot name an employee.
        // Require a clear runner-up margin and agreement from two independent clean turns.
        if (!group.canUseTurns() || samples == null || samples.size() != 2) return false;
        var first = samples.get(0);
        var second = samples.get(1);
        if (!valid(first) || !valid(second)) return false;
        double agreement = similarity(first, second);
        if (agreement < SAME_VISIT_VOICE || agreement >= 0.995) return false;
        for (var turn : samples) {
            if (similarity(voice, turn) < SAME_VISIT_VOICE) return false;
            var individual = rank(turn, registry);
            if (individual.index() != group.index() || !individual.confident(0.40, 0.15)) return false;
        }
        return true;
    }

    private static double similarity(List<Double> first, List<Double> second) {
        double score = 0;
        for (int i = 0; i < first.size(); i++) score += first.get(i) * second.get(i);
        return score;
    }

    private record Ranking(int index, int candidates, double best, double second) {
        boolean canUseTurns() {
            return candidates >= 2 && confident(0.48, 0.20);
        }
        boolean confident(double minimum, double margin) {
            return index >= 0 && best >= minimum && best - second >= margin;
        }
    }

    private static Ranking rank(List<Double> voice, List<List<Double>> registry) {
        int index = -1, candidates = 0;
        double best = -1, second = -1;
        for (int i = 0; i < registry.size(); i++) {
            var reference = registry.get(i);
            if (!valid(reference)) continue;
            candidates++;
            double score = similarity(voice, reference);
            if (score > best) {
                second = best;
                best = score;
                index = i;
            } else {
                second = Math.max(second, score);
            }
        }
        return new Ranking(index, candidates, best, second);
    }
}
