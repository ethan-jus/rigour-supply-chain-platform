package com.rigour.sales.application.service;

import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository.PunchPhotoObject;
import com.rigour.sales.infrastructure.config.SalesEvidenceProperties;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.file.FileMetadata;
import com.rigour.shared.file.FileStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
public class SalesPunchPhotos {
    private final FileStorage files;
    private final SalesEvidenceProperties limits;
    private final SalesWorkAttendanceRepository attendance;

    public SalesPunchPhotos(FileStorage files, SalesEvidenceProperties limits, SalesWorkAttendanceRepository attendance) {
        this.files = files;
        this.limits = limits;
        this.attendance = attendance;
    }

    SalesPhotoFile read(MultipartFile file) {
        return file == null ? null : SalesPhotoFile.read(file, limits);
    }

    PunchPhotoObject save(UUID tenant, UUID punchId, SalesPhotoFile photo, Instant received) {
        if (photo == null) return null;
        String extension = photo.mediaType().equals("image/jpeg") ? ".jpg" : ".png";
        String key = tenant + "/attendance/" + punchId + extension;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    try { files.delete(tenant.toString(), key); }
                    catch (RuntimeException ex) { LoggerFactory.getLogger(SalesPunchPhotos.class).warn("打卡照片回滚清理失败 {}", punchId, ex); }
                }
            }
        });
        try {
            files.put(new FileMetadata(tenant.toString(), key, punchId + extension, photo.mediaType(),
                    photo.bytes().length, photo.sha256(), received.atOffset(ZoneOffset.UTC)), new ByteArrayInputStream(photo.bytes()));
        } catch (RuntimeException ex) { throw photoStorageError("打卡照片保存失败，请重试", ex); }
        return new PunchPhotoObject(key, photo.mediaType(), photo.sha256());
    }

    SalesWorkManagementService.EvidenceContent content(UUID tenant, UUID profile, UUID punchId) {
        var photo = attendance.findPunchPhoto(tenant, profile, punchId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "打卡照片不存在", List.of()));
        try (var source = files.open(tenant.toString(), photo.objectKey())) {
            var bytes = source.readAllBytes();
            if (!SalesPhotoFile.sha256Hex(bytes).equals(photo.sha256()))
                throw new BusinessException(ErrorCode.SALES_EVIDENCE_STORAGE_FAILED, "打卡照片校验失败", List.of());
            return new SalesWorkManagementService.EvidenceContent(photo.mediaType(), bytes);
        } catch (IOException | RuntimeException ex) {
            if (ex instanceof BusinessException error && error.getErrorCode() == ErrorCode.SALES_EVIDENCE_STORAGE_FAILED) throw error;
            throw photoStorageError("打卡照片读取失败，请重试", ex);
        }
    }

    private static BusinessException photoStorageError(String message, Throwable cause) {
        var failure = new BusinessException(ErrorCode.SALES_EVIDENCE_STORAGE_FAILED, message, List.of());
        failure.initCause(cause);
        return failure;
    }
}
