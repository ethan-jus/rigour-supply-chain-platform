package com.rigour.order.api.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPage;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.export.ExportJobs;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

class RegisterCsvTest {
    @Test
    void batchedCsvPreservesEveryRow() {
        for (int total : new int[] {0, 199, 200, 201, 3000, 10000, 50000}) {
            var bytes = new ByteArrayOutputStream();
            var progress = mock(ExportJobs.Progress.class);
            var csv = new RegisterCsv(progress, bytes);
            csv.start(new String[] {"编号", "备注", "金额"});
            for (int i = 0; i < Math.max(total, 1); i += 200) {
                var items =
                        java.util.stream.IntStream.range(i, Math.min(i + 200, total))
                                .boxed()
                                .toList();
                csv.page(
                        new OrderRegisterPage<>(total, i, 200, items, Map.of(), null),
                        i,
                        id -> List.of(id.toString(), "=1,2", "-2.35"));
            }
            var lines = bytes.toString(StandardCharsets.UTF_8).lines().iterator();
            assertEquals("\uFEFF编号,备注,金额", lines.next());
            for (int i = 0; i < total; i++) assertEquals(i + ",\"'=1,2\",-2.35", lines.next());
            assertFalse(lines.hasNext());
            verify(progress, atLeastOnce()).update(total, total);
        }
    }

    @Test
    void neverReturnPartialResults() {
        var csv = new RegisterCsv(mock(ExportJobs.Progress.class), OutputStream.nullOutputStream());
        assertThrows(
                RequestValidationException.class,
                () ->
                        csv.page(
                                new OrderRegisterPage<>(201, 0, 200, List.of(1), null, null),
                                0,
                                i -> List.of("a")));
        assertThrows(
                RequestValidationException.class,
                () ->
                        RegisterCsv.small(
                                "old.csv",
                                old ->
                                        old.page(
                                                new OrderRegisterPage<>(
                                                        1001, 0, 200, List.of(1), null, null),
                                                0,
                                                i -> List.of("a"))));
    }
}
