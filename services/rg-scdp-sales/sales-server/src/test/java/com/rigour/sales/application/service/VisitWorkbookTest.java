package com.rigour.sales.application.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.sales.api.v1.model.FieldworkReport.Visit;
import com.rigour.sales.application.port.out.*;
import com.rigour.sales.application.port.out.SalesWorkEvidenceRepository.PhotoEvidenceRow;
import com.rigour.sales.application.service.FieldworkReportService.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.export.ExportJobs;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.zip.*;

import javax.imageio.ImageIO;

class VisitWorkbookTest {
    final UUID user = UUID.randomUUID(), tenant = UUID.randomUUID();
    final FieldworkReportService reports = mock(FieldworkReportService.class);
    final SalesManagementScope scopes = mock(SalesManagementScope.class);
    final SalesWorkEvidenceRepository evidence = mock(SalesWorkEvidenceRepository.class);
    final SalesWorkManagementService photos = mock(SalesWorkManagementService.class);
    final ExportJobs.Progress progress = mock(ExportJobs.Progress.class);
    final VisitWorkbook writer =
            new VisitWorkbook(
                    reports,
                    scopes,
                    mock(SalesManagementDirectory.class),
                    evidence,
                    photos,
                    "https://test.invalid/");
    final LocalDate day = LocalDate.of(2026, 12, 1);

    ExportQuery query(boolean images) {
        return new ExportQuery(
                day, day, null, null, null, false, null, null, null, null, null, null, false, null,
                images, false, false);
    }

    @BeforeEach
    void setup() {
        TestAuthorizationContext.set(
                new CallerIdentity(
                        "TENANT",
                        user,
                        tenant,
                        user,
                        null,
                        UUID.randomUUID(),
                        1,
                        1,
                        1,
                        Set.of(),
                        Set.of()));
        when(scopes.resolve(any(), anyString()))
                .thenReturn(new SalesManagementDirectory.Access(true, Set.of()));
    }

    @AfterEach
    void clear() {
        TestAuthorizationContext.clear();
    }

    private void fixture(int n) {
        fixture(n, false);
    }

    private void fixture(int n, boolean open) {
        doAnswer(
                        call -> {
                            LedgerSink sink = call.getArgument(1);
                            sink.start(n);
                            for (int i = 0; i < n; i += 200) {
                                List<Visit> batch = new ArrayList<>();
                                for (int k = i; k < Math.min(n, i + 200); k++) {
                                    batch.add(
                                            new Visit(
                                                    new UUID(0, k),
                                                    user,
                                                    day,
                                                    "001",
                                                    "员工",
                                                    "门店" + k,
                                                    null,
                                                    "DONE",
                                                    Instant.EPOCH,
                                                    open ? null : Instant.EPOCH.plusSeconds(600),
                                                    null,
                                                    null,
                                                    null,
                                                    null,
                                                    k,
                                                    "PENDING",
                                                    "VOICE_ANALYSIS_PENDING",
                                                    null,
                                                    10,
                                                    1,
                                                    1,
                                                    1,
                                                    5000,
                                                    null,
                                                    "市",
                                                    "部门",
                                                    Instant.EPOCH,
                                                    true,
                                                    5000L,
                                                    "沟通",
                                                    null,
                                                    null,
                                                    null));
                                }
                                sink.batch(batch, Map.of(), Map.of(), Map.of());
                            }
                            return null;
                        })
                .when(reports)
                .export(any(), any());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(
            named = "export.stress",
            matches = "true")
    void fiftyThousandWorkbook(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder)
            throws Exception {
        fixture(50000);
        var target = folder.resolve("report.xlsx");
        var start = System.nanoTime();
        var memory = new long[1];
        var bounded =
                new ExportJobs.Progress() {
                    public void check() {
                        var runtime = Runtime.getRuntime();
                        memory[0] =
                                Math.max(memory[0], runtime.totalMemory() - runtime.freeMemory());
                    }

                    public void update(long n, long total) {
                        check();
                    }
                };
        try (var out = new BufferedOutputStream(java.nio.file.Files.newOutputStream(target))) {
            writer.generate(query(false), bounded, out);
        }
        try (var zip = new ZipFile(target.toFile())) {
            assertNotNull(zip.getEntry("xl/worksheets/sheet3.xml"));
            assertNull(zip.getEntry("xl/worksheets/sheet4.xml"));
        }
        verifyNoInteractions(evidence, photos);
        System.out.printf(
                "VISIT_50K bytes=%d elapsedMs=%d observedHeapMiB=%d maxHeapMiB=%d%n",
                java.nio.file.Files.size(target),
                (System.nanoTime() - start) / 1000000,
                memory[0] >> 20,
                Runtime.getRuntime().maxMemory() >> 20);
    }

    @Test
    void threeThousandVisitsWithoutMediaCalls() throws Exception {
        fixture(3000);
        var bytes = new ByteArrayOutputStream();
        writer.generate(query(false), progress, bytes);
        verify(progress).update(3000, 3000);
        verifyNoInteractions(evidence, photos);
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes.toByteArray()))) {
            var sheet = book.getSheetAt(0);
            assertEquals(3001, sheet.getPhysicalNumberOfRows());
            for (int i = 1; i <= 3000; i++) {
                var row = sheet.getRow(i);
                assertEquals("门店" + (i - 1), row.getCell(1).getStringCellValue());
                assertEquals("无权限", row.getCell(12).getStringCellValue());
                assertFalse(row.getCell(13).getStringCellValue().contains("PENDING"));
                assertTrue(
                        row.getCell(14)
                                .getHyperlink()
                                .getAddress()
                                .contains(new UUID(0, i - 1).toString()));
            }
        }
    }

    @Test
    void unclosedVisitIsLabelledWithoutReadingPhoto() throws Exception {
        fixture(1, true);
        var bytes = new ByteArrayOutputStream();
        writer.generate(query(true), progress, bytes);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertNotNull(zip.getNextEntry());
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(zip.readAllBytes()))) {
                assertEquals(
                        "未签退，暂不可查看", book.getSheetAt(0).getRow(1).getCell(12).getStringCellValue());
            }
        }
        verifyNoInteractions(photos);
    }

    @Test
    void imageArchiveSplitsAndEmbedsVerifiedThumbnail() throws Exception {
        fixture(501);
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB), "png", png);
        var first = new UUID(0, 0);
        when(evidence.exportPhotos(eq(tenant), anyList()))
                .thenAnswer(
                        call ->
                                ((List<?>) call.getArgument(1)).contains(first)
                                        ? List.of(
                                                new PhotoEvidenceRow(
                                                        user,
                                                        first,
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        "image/png",
                                                        png.size(),
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        null))
                                        : List.of());
        when(photos.exportEvidencePhoto(any())).thenReturn(png.toByteArray());
        var bytes = new ByteArrayOutputStream();
        writer.generate(query(true), progress, bytes);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            for (int count : new int[] {500, 1}) {
                assertNotNull(zip.getNextEntry());
                try (var book = new XSSFWorkbook(new ByteArrayInputStream(zip.readAllBytes()))) {
                    assertEquals(count + 1, book.getSheetAt(0).getPhysicalNumberOfRows());
                    assertEquals(count == 500 ? 1 : 0, book.getAllPictures().size());
                }
            }
            assertNull(zip.getNextEntry());
        }
        verify(photos).exportEvidencePhoto(any());
    }

    @Test
    void threeThousandImageRowsPreserveSixVolumesEvenWhenPhotosAreMissing() throws Exception {
        fixture(3000);
        var bytes = new ByteArrayOutputStream();
        writer.generate(query(true), progress, bytes);
        verify(progress).update(3000, 3000);
        verify(progress).warning(startsWith("3000 "));
        verify(evidence, times(15)).exportPhotos(eq(tenant), anyList());
        verifyNoInteractions(photos);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            for (int i = 1; i <= 6; i++) {
                assertEquals("拜访记录-%02d.xlsx".formatted(i), zip.getNextEntry().getName());
                try (var book = new XSSFWorkbook(new ByteArrayInputStream(zip.readAllBytes()))) {
                    var sheet = book.getSheetAt(0);
                    assertEquals(501, sheet.getPhysicalNumberOfRows());
                    assertEquals(
                            "门店" + (i * 500 - 1),
                            sheet.getRow(500).getCell(1).getStringCellValue());
                    assertEquals("照片不可用", sheet.getRow(500).getCell(12).getStringCellValue());
                }
            }
            assertNull(zip.getNextEntry());
        }
    }

    @Test
    void rejectImagesBeforeFetchingAnythingWhenOverBudget() {
        fixture(3001);
        assertThrows(
                RequestValidationException.class,
                () -> writer.generate(query(true), progress, OutputStream.nullOutputStream()));
        verifyNoInteractions(evidence, photos);
        assertThrows(AuthorizationDeniedException.class, () -> writer.access(query(true)));
    }
}
