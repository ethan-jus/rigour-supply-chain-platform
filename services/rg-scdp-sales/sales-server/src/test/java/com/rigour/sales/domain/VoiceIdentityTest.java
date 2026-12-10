package com.rigour.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class VoiceIdentityTest {
    private record Voice(int id, List<Double> embedding, List<List<Double>> samples) implements VoiceIdentity.Observation {}
    private List<Double> vector(double x,double y) {
        var result=new ArrayList<Double>(java.util.Collections.nCopies(192,0.0));
        result.set(0,x);result.set(1,y);return result;
    }
    @Test void severalConsistentFragmentsSuggestANameWithoutConfirmingIt() {
        var registry=List.of(vector(1,0),vector(-1,0));
        var voices=new ArrayList<Voice>();
        for (int i=0;i<3;i++) {
            double x=.49+i*.015;
            double radius=Math.sqrt(1-x*x);
            var embedding=vector(x,radius*Math.cos(i*.25));
            embedding.set(2,radius*Math.sin(i*.25));
            voices.add(new Voice(i,embedding,List.of(embedding)));
        }
        var confirmed=VoiceIdentity.matchVisit(voices,registry);
        assertThat(confirmed).isEmpty();
        assertThat(VoiceIdentity.possibleVisitMatches(voices,registry,confirmed)).hasSize(3).containsEntry(0,0);
        assertThat(VoiceIdentity.possibleVisitMatches(voices.subList(0,2),registry,confirmed)).isEmpty();
        var duplicate=voices.getFirst();
        assertThat(VoiceIdentity.possibleVisitMatches(List.of(duplicate,new Voice(1,duplicate.embedding(),duplicate.samples()),
                new Voice(2,duplicate.embedding(),duplicate.samples())),registry,confirmed)).isEmpty();
        var competitor=vector(.51,-Math.sqrt(1-.51*.51));
        voices.add(new Voice(3,competitor,List.of(competitor)));
        assertThat(VoiceIdentity.possibleVisitMatches(voices,registry,confirmed)).isEmpty();
    }
    @Test void identifiesRegisteredColleagueRatherThanAssumingVisitOwner() {
        assertThat(VoiceIdentity.match(vector(0,1),List.of(vector(1,0),vector(0,1)))).isEqualTo(1);
    }
    @Test void rejectsUnregisteredAndAmbiguousSpeakers() {
        assertThat(VoiceIdentity.match(vector(0,1),List.of(vector(1,0)))).isNull();
        assertThat(VoiceIdentity.match(vector(1,0),List.of(vector(1,0),vector(.99,Math.sqrt(1-.99*.99))))).isNull();
        assertThat(VoiceIdentity.match(vector(1,0),List.of())).isNull();
    }
    @Test void rejectsMalformedFeaturesInsteadOfInventingAnIdentity() {
        assertThat(VoiceIdentity.valid(List.of(1.0))).isFalse();
        assertThat(VoiceIdentity.valid(vector(Double.NaN,0))).isFalse();
        assertThat(VoiceIdentity.valid(vector(0,0))).isFalse();
        assertThat(VoiceIdentity.match(vector(1,0),List.of(vector(Double.POSITIVE_INFINITY,0)))).isNull();
    }
    @Test void repeatedClearSpeechMayIdentifyAColleagueAcrossRecordingConditions() {
        var first=vector(.46,Math.sqrt(1-.46*.46));
        var second=vector(.52,.69);
        second.set(2,Math.sqrt(1-.52*.52-.69*.69));
        var average=new ArrayList<>(first);
        for(int i=0;i<average.size();i++) average.set(i,first.get(i)+second.get(i));
        double norm=Math.sqrt(average.stream().mapToDouble(x->x*x).sum());
        average.replaceAll(x->x/norm);
        var bank=List.of(vector(-1,0),vector(1,0));
        assertThat(VoiceIdentity.match(average,bank)).isNull();
        assertThat(VoiceIdentity.match(average,List.of(first,second),bank)).isEqualTo(1);
        assertThat(VoiceIdentity.match(average,List.of(first),bank)).isNull();
        assertThat(VoiceIdentity.match(average,List.of(first,first),bank)).isNull();
        assertThat(VoiceIdentity.match(average,List.of(first,second),List.of(vector(1,0)))).isNull();
        assertThat(VoiceIdentity.match(average,List.of(first,second),List.of(vector(1,0),vector(.99,.141)))).isNull();
        assertThat(VoiceIdentity.match(average,List.of(first,vector(-1,0)),bank)).isNull();
    }

    @Test void differentVisitVoicesCompetingForTheSameEmployeeRemainAnonymous() {
        var first = new Voice(0, vector(.8,.6), List.of());
        var second = new Voice(1, vector(.8,-.6), List.of());
        var third = new Voice(2, vector(-1,0), List.of());
        assertThat(VoiceIdentity.matchVisit(List.of(first,second,third), List.of(vector(1,0),vector(-1,0))))
                .containsOnly(java.util.Map.entry(2,1));
    }

    @Test void aMonologueRequiresADirectMatchWhenIndependentTurnsAreAvailable() {
        var first = vector(.62,.72);
        first.set(2,Math.sqrt(1-.62*.62-.72*.72));
        var second = new ArrayList<>(first);
        second.set(2,-first.get(2));
        double norm = Math.hypot(.62,.72);
        var voice = new Voice(0,vector(.62/norm,.72/norm),List.of(first,second));
        var bank = List.of(vector(1,0),vector(-1,0));
        assertThat(VoiceIdentity.match(voice.embedding(),bank)).isZero();
        assertThat(VoiceIdentity.matchVisit(List.of(voice),bank)).isEmpty();
        assertThat(VoiceIdentity.matchVisit(List.of(new Voice(0,vector(1,0),List.of(vector(.9,Math.sqrt(.19))))),bank))
                .containsEntry(0,0);
    }

    @Test void repeatedIndependentTurnsCanSuggestButNotConfirmALoneSpeaker() {
        var first = vector(.57, Math.sqrt(1-.57*.57));
        var second = vector(.56, .69);
        second.set(2, Math.sqrt(1-.56*.56-.69*.69));
        var voice = new Voice(0, first, List.of(first,second));
        var bank = List.of(vector(1,0), vector(-1,0));
        assertThat(VoiceIdentity.matchVisit(List.of(voice),bank)).isEmpty();
        assertThat(VoiceIdentity.possibleVisitMatches(List.of(voice),bank,java.util.Map.of())).containsEntry(0,0);
        for (var turns : List.of(List.of(first), List.of(first,first), List.of(first,vector(-1,0)))) {
            assertThat(VoiceIdentity.possibleVisitMatches(List.of(new Voice(0,first,turns)),bank,java.util.Map.of())).isEmpty();
        }
    }
    @Test void aBorderlineNameMustStandOutFromOtherPeopleHeardInTheSameVisit() {
        var first = vector(.58,.75);
        first.set(2,Math.sqrt(1-.58*.58-.75*.75));
        var second = new ArrayList<>(first);
        second.set(2,-first.get(2));
        var candidate = new Voice(0,vector(.6,.8),List.of(first,second));
        var bank = List.of(vector(1,0),vector(-1,0));
        var similarToEmployee = vector(.56,-Math.sqrt(1-.56*.56));
        var competitor = new Voice(1,similarToEmployee,List.of(similarToEmployee));
        assertThat(VoiceIdentity.match(candidate.embedding(),candidate.samples(),bank)).isZero();
        assertThat(VoiceIdentity.matchVisit(List.of(candidate,competitor),bank)).isEmpty();
        var differentPerson = new Voice(2,vector(.15,-Math.sqrt(1-.15*.15)),List.of());
        assertThat(VoiceIdentity.matchVisit(List.of(candidate,differentPerson),bank)).containsOnly(java.util.Map.entry(0,0));
        var softerCandidate = new Voice(0,vector(.5,Math.sqrt(.75)),List.of(first,second));
        var unlikelyRival = new Voice(1,vector(.43,-Math.sqrt(1-.43*.43)),List.of());
        assertThat(VoiceIdentity.matchVisit(List.of(softerCandidate,unlikelyRival),bank)).containsOnly(java.util.Map.entry(0,0));
    }
}
