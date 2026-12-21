package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.model.FieldworkReport.*;
import com.rigour.sales.application.port.out.FieldworkFacts.VisitFact;
import com.rigour.sales.application.port.out.SalesManagementDirectory;
import com.rigour.sales.application.port.out.SalesManagementDirectory.Access;
import com.rigour.sales.application.port.out.SalesWorkEvidenceRepository;
import com.rigour.sales.application.port.out.SalesWorkEvidenceRepository.PhotoEvidenceRow;
import com.rigour.sales.application.service.FieldworkReportService.ExportQuery;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.export.ExportJobs;

import org.apache.poi.common.usermodel.HyperlinkType;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.*;

@Service
public class VisitWorkbook {
    private static final String PHOTO = "sales:evidence:sensitive:read";
    private static final String AUDIO = "sales:recording:sensitive:play";
    private static final String MAP = "sales:location:sensitive:read";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Asia/Shanghai"));
    private final FieldworkReportService reports;
    private final SalesManagementScope scopes;
    private final SalesManagementDirectory directory;
    private final SalesWorkEvidenceRepository evidence;
    private final SalesWorkManagementService management;
    private final String portal;

    public VisitWorkbook(
            FieldworkReportService reports,
            SalesManagementScope scopes,
            SalesManagementDirectory directory,
            SalesWorkEvidenceRepository evidence,
            SalesWorkManagementService management,
            @Value("${rigour.export.portal-url:https://scm.wpbsaedu.cn}") String portal) {
        this.reports = reports;
        this.scopes = scopes;
        this.directory = directory;
        this.evidence = evidence;
        this.management = management;
        this.portal = portal.replaceAll("/+$", "");
    }

    public Object access(ExportQuery q) {
        var caller = AuthorizationContext.requireCurrent();
        List<String> required =
                new ArrayList<>(
                        List.of(
                                SalesManagementScope.VISIT_RECORD_READ,
                                "sales:visit-record:export"));
        if (Boolean.TRUE.equals(q.images()) || AuthorizationContext.hasPermission(PHOTO))
            required.add(PHOTO);
        if (Boolean.TRUE.equals(q.audio())) required.add(AUDIO);
        if (Boolean.TRUE.equals(q.map())) {
            required.add(MAP);
            required.add(SalesManagementScope.FIELDWORK_READ);
        }
        if ("VOICE_ONLY".equals(q.assessment())) required.add("sales:risk:read");
        return required.stream()
                .map(
                        action -> {
                            AuthorizationContext.requirePermission(action);
                            return directory.authorization(caller, action);
                        })
                .toList();
    }

    private Access scope(boolean requested, String permission) {
        return requested
                ? scopes.resolve(AuthorizationContext.requireCurrent(), permission)
                : new Access(false, Set.of());
    }

    public void generate(ExportQuery query, ExportJobs.Progress progress, OutputStream file)
            throws IOException {
        try (var sink = new Sheets(query, progress, file)) {
            reports.export(query, sink);
            sink.finishPart();
            if (sink.unavailablePhotos > 0)
                progress.warning(sink.unavailablePhotos + " 张门头照未嵌入，原因已标注在文件中");
        }
    }

    private final class Sheets implements FieldworkReportService.LedgerSink, AutoCloseable {
        final ExportJobs.Progress progress;
        final OutputStream file;
        final ZipOutputStream zip;
        final boolean map, images;
        final Access location, audio, photos;
        SXSSFWorkbook book;
        Sheet sheet;
        int done, total, part, imageBytes;
        long inputBytes, nextPhoto = System.nanoTime();
        int unavailablePhotos;

        Sheets(ExportQuery query, ExportJobs.Progress progress, OutputStream file) {
            this.progress = progress;
            this.file = file;
            map = Boolean.TRUE.equals(query.map());
            images = Boolean.TRUE.equals(query.images());
            location = scope(map, MAP).intersect(scope(map, SalesManagementScope.FIELDWORK_READ));
            audio = scope(Boolean.TRUE.equals(query.audio()), AUDIO);
            photos = scope(images || AuthorizationContext.hasPermission(PHOTO), PHOTO);
            zip = images ? new ZipOutputStream(file) : null;
            if (zip != null) zip.setLevel(Deflater.NO_COMPRESSION);
        }

        public void check() {
            progress.check();
        }

        public void start(int total) {
            this.total = total;
            if (total == 0) throw new RequestValidationException("没有符合条件的记录");
            if (images && total > 3000)
                throw new RequestValidationException("含图导出每次最多 3000 条，请缩小范围或使用标准明细");
            progress.update(0, total);
        }

        private void startSheet() {
            if (book == null) {
                book = new SXSSFWorkbook(100);
                book.setCompressTempFiles(true);
                part++;
                imageBytes = 0;
            }
            sheet = book.createSheet("拜访记录" + (book.getNumberOfSheets() + 1));
            sheet.createFreezePane(0, 1);
            String[] headers = {
                "日期", "门店", "地区", "业务员", "部门", "到店", "离店", "类型", "拜访数", "停留", "沟通结果", "录音", "门头照片",
                "核验", "拜访详情", "地图"
            };
            int[] widths = {14, 36, 20, 16, 22, 10, 10, 9, 10, 14, 22, 14, 21, 40, 14, 14};
            var font = book.createFont();
            font.setBold(true);
            var style = book.createCellStyle();
            style.setFont(font);
            Row title = sheet.createRow(0);
            for (int i = 0; i < headers.length - (map ? 0 : 1); i++) {
                sheet.setColumnWidth(i, widths[i] * 256);
                var c = title.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(style);
            }
        }

        void finishPart() throws IOException {
            if (book == null) return;
            progress.check();
            if (zip != null) zip.putNextEntry(new ZipEntry("拜访记录-%02d.xlsx".formatted(part)));
            book.write(zip == null ? file : zip);
            if (zip != null) zip.closeEntry();
            book.close();
            book = null;
            sheet = null;
        }

        @Override
        public void close() throws IOException {
            try {
                if (book != null) book.close();
            } finally {
                if (zip != null) zip.close();
            }
        }

        public void batch(
                List<Visit> items,
                Map<UUID, VisitFact> details,
                Map<UUID, StoreVisitCounts> counts,
                Map<UUID, String> regions) {
            Map<UUID, PhotoEvidenceRow> first = new HashMap<>();
            if (images) {
                var ids =
                        items.stream()
                                .filter(v -> v.hasStorefrontPhoto() && photos.allows(v.employee()))
                                .map(Visit::id)
                                .toList();
                for (var photo :
                        evidence.exportPhotos(
                                AuthorizationContext.requireCurrent().tenantId(), ids))
                    first.put(photo.visitId(), photo);
            }
            for (var visit : items) {
                check();
                try {
                    row(
                            visit,
                            details.get(visit.id()),
                            counts.get(visit.id()),
                            regions.get(visit.id()),
                            first.get(visit.id()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                done++;
                if (images || done % 200 == 0 || done == total) progress.update(done, total);
            }
        }

        private void row(
                Visit v,
                VisitFact fact,
                StoreVisitCounts count,
                String region,
                PhotoEvidenceRow photo)
                throws IOException {
            if (images
                    && sheet != null
                    && (sheet.getLastRowNum() >= 500 || imageBytes >= 24 * 1024 * 1024))
                finishPart();
            if (sheet == null || sheet.getLastRowNum() >= 20_000) startSheet();
            Row r = sheet.createRow(sheet.getLastRowNum() + 1);
            String name = text(v.store(), text(v.customer(), "门店待关联"));
            String stay =
                    v.departed() == null || "TEMPORARY_H5".equals(v.reason())
                            ? "—"
                            : Math.max(0, Duration.between(v.arrived(), v.departed()).toMinutes())
                                    + " 分钟";
            String[] cols = {
                v.date().toString(),
                name,
                text(region, "—"),
                text(v.name(), "—"),
                text(v.departmentName(), "—"),
                TIME.format(v.arrived()),
                v.departed() == null ? "进行中" : TIME.format(v.departed()),
                count == null ? "—" : count.salespersonVisits() == 1 ? "初访" : "回访",
                "—",
                stay,
                text(v.communicationResult(), "未记录"),
                recording(v, audio.allows(v.employee())),
                !photos.allows(v.employee()) ? "无权限" : v.hasStorefrontPhoto() ? "有" : "—",
                assessment(v),
                "查看详情"
            };
            for (int i = 0; i < cols.length; i++) r.createCell(i).setCellValue(cols[i]);
            if (count != null) r.getCell(8).setCellValue(count.storeVisits());
            link(
                    r.getCell(14),
                    portal
                            + "/#/supply-chain/sales/visits/records?detail="
                            + v.id()
                            + "&detailDate="
                            + v.date());
            if (map) {
                var cell = r.createCell(15);
                if (!location.allows(v.employee())) cell.setCellValue("无权限");
                else if (fact.longitude() == null || fact.latitude() == null)
                    cell.setCellValue("无坐标");
                else {
                    cell.setCellValue("高德地图");
                    link(
                            cell,
                            "https://uri.amap.com/marker?position="
                                    + fact.longitude()
                                    + ","
                                    + fact.latitude()
                                    + "&name="
                                    + URLEncoder.encode(name, StandardCharsets.UTF_8)
                                    + "&coordinate=gaode&callnative=0&src=rigour-crm");
                }
            }
            if (images && v.hasStorefrontPhoto()) {
                if (!photos.allows(v.employee())) r.getCell(12).setCellValue("无权限");
                else if (v.departed() == null) r.getCell(12).setCellValue("未签退，暂不可查看");
                else if (photo == null) r.getCell(12).setCellValue("照片不可用");
                else addPhoto(r, photo);
                if (r.getCell(12).getCellType() != CellType.BLANK) unavailablePhotos++;
            }
        }

        private void link(Cell cell, String url) {
            var hyperlink = book.getCreationHelper().createHyperlink(HyperlinkType.URL);
            hyperlink.setAddress(url);
            cell.setHyperlink(hyperlink);
        }

        private void addPhoto(Row row, PhotoEvidenceRow photo) {
            if (photo.objectSizeBytes() < 1 || photo.objectSizeBytes() > 10 * 1024 * 1024) {
                row.getCell(12).setCellValue("原图过大");
                return;
            }
            inputBytes += photo.objectSizeBytes();
            if (inputBytes > 3L * 1024 * 1024 * 1024)
                throw new RequestValidationException("原图总量超限，请缩小范围");
            // Bound cold reads even when object storage responds immediately.
            long wait = nextPhoto - System.nanoTime();
            if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
            check();
            nextPhoto = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(350);
            byte[] thumbnail;
            try {
                // Keep the same CRM ownership, city-manager, evidence and audit checks as
                // interactive reads.
                thumbnail = VisitThumbnail.render(management.exportEvidencePhoto(photo));
            } catch (AuthorizationDeniedException denied) {
                row.getCell(12).setCellValue("无权限");
                return;
            } catch (IOException | BusinessException unavailable) {
                row.getCell(12).setCellValue("读取失败");
                return;
            }
            imageBytes += thumbnail.length;
            row.getCell(12).setBlank();
            row.setHeightInPoints(75);
            var anchor = book.getCreationHelper().createClientAnchor();
            anchor.setCol1(12);
            anchor.setRow1(row.getRowNum());
            anchor.setCol2(13);
            anchor.setRow2(row.getRowNum() + 1);
            sheet.createDrawingPatriarch()
                    .createPicture(anchor, book.addPicture(thumbnail, Workbook.PICTURE_TYPE_JPEG));
        }
    }

    private static String text(String s, String other) {
        return s == null || s.isBlank() ? other : s;
    }

    private static String recording(Visit v, boolean allowed) {
        if (!allowed) return "无权限";
        if (v.files() == 0) return "—";
        long ms =
                v.playbackMillis() != null
                        ? v.playbackMillis()
                        : v.verifiedFiles() == v.files() ? v.verifiedMillis() : 0;
        return ms <= 0 ? "时长待确认" : "%02d:%02d".formatted(ms / 60000, ms / 1000 % 60);
    }

    private static final Map<String, String> STATES =
            Map.of(
                    "VALID",
                    "有效",
                    "VISITED",
                    "拜访",
                    "COMMUNICATED",
                    "沟通",
                    "CANCELLED",
                    "已取消",
                    "INVALID",
                    "核验未通过",
                    "PENDING",
                    "待核",
                    "IN_PROGRESS",
                    "进行中",
                    "UNKNOWN",
                    "待同步");
    private static final Map<String, String> REASONS =
            Map.ofEntries(
                    Map.entry("OFFLINE_LOCATION_REVIEW", "离线材料等待系统审核"),
                    Map.entry("AUTO_EVIDENCE_COMPLETE", "客观条件已满足"),
                    Map.entry("RECORDING_PENDING", "录音上传核验中"),
                    Map.entry("WORK_DAY_CUTOFF", "作业日已截止，拜访未结束"),
                    Map.entry("VISIT_TIME_INVALID", "到离店时间异常"),
                    Map.entry("RESULT_MISSING", "待提交结果"),
                    Map.entry("CONTACT_NOT_CONFIRMED", "未确认客户沟通"),
                    Map.entry("DWELL_TOO_SHORT", "停留时长不足"),
                    Map.entry("STOREFRONT_PHOTO_MISSING", "缺少有效门头照"),
                    Map.entry("RECORDING_UNVERIFIED", "录音尚未通过技术校验"),
                    Map.entry("NO_SPEECH_LIMIT_EXCEEDED", "无人声占比超过拜访规则上限"),
                    Map.entry("VOICE_ANALYSIS_PENDING", "等待完整人声分析"),
                    Map.entry("RECORDING_TOO_SHORT", "录音时长不足"),
                    Map.entry("TRANSCRIPTION_PENDING", "录音转写中"),
                    Map.entry("TRANSCRIPTION_ERROR", "录音转写处理异常"),
                    Map.entry("TRANSCRIPTION_MISSING", "缺少可转写录音"),
                    Map.entry("CONTENT_UNAVAILABLE", "未取得可靠的内容核验结果"),
                    Map.entry("AI_REVIEW_REQUIRED", "内容核验存在疑点"),
                    Map.entry("AI_LOW_CONFIDENCE", "内容核验置信度不足"),
                    Map.entry("SUBMISSION_AFTER_DEADLINE", "归属到期后提交"),
                    Map.entry("TEMPORARY_H5", "临时打卡历史记录"),
                    Map.entry("RECORDING_SILENCE", "录音需试听复核"));

    private static String assessment(Visit v) {
        String state = STATES.getOrDefault(text(v.assessment(), "UNKNOWN"), "待同步");
        if ("VALID".equals(v.assessment()) || v.reason() == null) return state;
        String reason =
                Arrays.stream(v.reason().split(","))
                        .map(REASONS::get)
                        .filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.joining("；"));
        return reason.isEmpty() ? state : state + " · " + reason;
    }
}
