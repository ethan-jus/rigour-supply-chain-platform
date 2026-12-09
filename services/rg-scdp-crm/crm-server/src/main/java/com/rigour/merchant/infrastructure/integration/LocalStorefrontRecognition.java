package com.rigour.merchant.infrastructure.integration;

import com.rigour.merchant.application.port.out.StorefrontRecognition;
import com.rigour.merchant.application.service.StorefrontPhoto;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class LocalStorefrontRecognition implements StorefrontRecognition {
    private static final Logger log = LoggerFactory.getLogger(LocalStorefrontRecognition.class);
    private final Semaphore slot = new Semaphore(1);
    private final ObjectMapper json;
    private final String python;

    public LocalStorefrontRecognition(ObjectMapper json,
            @Value("${rigour.crm.storefront-ocr-python}") String python) {
        this.json = json;
        this.python = python;
    }

    @Override public Result recognize(String name, StorefrontPhoto photo) {
        if (!slot.tryAcquire()) return Result.unavailable("门头识别繁忙，请稍后重新提交");
        Path dir = null;
        Process job = null;
        try {
            dir = Files.createTempDirectory("crm-storefront-");
            Path script = dir.resolve("recognize.py"), input = dir.resolve("photo"), output = dir.resolve("result");
            try (var resource = getClass().getResourceAsStream("/ocr/storefront.py")) {
                Files.copy(resource, script);
            }
            Files.write(input, photo.bytes());
            job = new ProcessBuilder(python, script.toString(), input.toString(), output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var stdin = job.getOutputStream()) { stdin.write(name.getBytes(StandardCharsets.UTF_8)); }
            if (job.waitFor(20, TimeUnit.SECONDS) && job.exitValue() == 0) {
                var result = json.readValue(Files.readAllBytes(output), Result.class);
                if (result.decision() != null && result.reason() != null && !result.reason().isBlank()) return result;
            }
            log.warn("Storefront OCR did not produce a result");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            log.warn("Storefront OCR unavailable ({})", failure.getClass().getSimpleName());
        } finally {
            if (job != null && job.isAlive()) job.destroyForcibly();
            if (dir != null) {
                try {
                    for (String file : new String[]{"photo", "result", "recognize.py"}) Files.deleteIfExists(dir.resolve(file));
                    Files.deleteIfExists(dir);
                } catch (IOException failure) { log.warn("Cannot clean storefront OCR temporary directory", failure); }
            }
            slot.release();
        }
        return Result.unavailable("门头识别暂不可用，请保留照片，稍后重试");
    }
}
