package com.rigour.order.api.controller;

import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPage;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.export.ExportJobs;

import org.springframework.http.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.*;
import java.util.regex.Pattern;

/**
 * One encoded line at a time. The old GET contract is only for small, bounded synchronous reads.
 */
final class RegisterCsv {
    private static final Semaphore LEGACY = new Semaphore(1);
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?%?");
    private final ExportJobs.Progress progress;
    private final OutputStream out;
    private long total = -1, written;
    private final Set<Long> ids = new HashSet<>();

    RegisterCsv(ExportJobs.Progress progress, OutputStream out) {
        this.progress = progress;
        this.out = out;
    }

    static ResponseEntity<byte[]> small(String name, Consumer<RegisterCsv> work) {
        if (!LEGACY.tryAcquire()) throw new RequestValidationException("正在导出，请使用导出中心");
        try {
            var bytes = new ByteArrayOutputStream();
            work.accept(new RegisterCsv(null, bytes));
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment().filename(name).build().toString())
                    .body(bytes.toByteArray());
        } finally {
            LEGACY.release();
        }
    }

    void start(String[] headers) {
        write("\uFEFF");
        line(List.of(headers));
    }

    <T> void page(OrderRegisterPage<T> page, int offset, Function<T, List<String>> values) {
        if (total < 0) total = page.total();
        if (progress == null && total > 1000)
            throw new RequestValidationException("超过 1000 条，请使用导出中心");
        if (progress != null) progress.update(offset, total);
        if (page.total() != total
                || page.begin() != offset
                || page.items().size() != Math.min(200, total - offset))
            throw new RequestValidationException("查询结果已变化，请重新导出");
        for (T item : page.items()) {
            Long id =
                    switch (item) {
                        case com.rigour.order.api.v1.model.OrderRegisterModels
                                                .OrderRegisterOrderView
                                        v ->
                                v.id();
                        case com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterLineView
                                        v ->
                                v.id();
                        case com.rigour.order.api.v1.model.OrderRegisterModels
                                                .OrderRegisterPaymentView
                                        v ->
                                v.id();
                        default -> null;
                    };
            if (id != null && !ids.add(id)) throw new RequestValidationException("查询结果重复，请重新导出");
            line(values.apply(item));
        }
        if (progress != null) {
            int next = offset + page.items().size();
            if (next < total) {
                // Leave a gap between database batches for interactive queries.
                java.util.concurrent.locks.LockSupport.parkNanos(
                        java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100));
            }
            progress.update(next, total);
        }
    }

    private void write(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        written += bytes.length;
        if (progress == null && written > 4 * 1024 * 1024)
            throw new RequestValidationException("请使用导出中心");
        try {
            out.write(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void line(List<String> fields) {
        var row = new StringJoiner(",", "", "\n");
        for (String raw : fields) {
            String value = Objects.toString(raw, "");
            String check = value.stripLeading();
            if (!check.isEmpty()
                    && "=+-@".indexOf(check.charAt(0)) >= 0
                    && !NUMBER.matcher(check).matches()) value = "'" + value;
            if (value.contains(",")
                    || value.contains("\"")
                    || value.contains("\n")
                    || value.contains("\r")) value = "\"" + value.replace("\"", "\"\"") + "\"";
            row.add(value);
        }
        write(row.toString());
    }
}
