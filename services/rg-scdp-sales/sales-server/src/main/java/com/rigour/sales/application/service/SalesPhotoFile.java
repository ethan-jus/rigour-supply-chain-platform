package com.rigour.sales.application.service;

import com.rigour.sales.infrastructure.config.SalesEvidenceProperties;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.io.ByteArrayInputStream;
import java.util.List;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

record SalesPhotoFile(byte[] bytes, String mediaType, String sha256) {
    private static final Set<String> SUPPORTED_IMAGE_TYPES = Set.of("image/jpeg", "image/png");

    static SalesPhotoFile read(MultipartFile file, SalesEvidenceProperties properties) {
        if (file == null || file.isEmpty()) throw invalid("照片不能为空");
        if (properties.getMaxPhotoBytes() <= 0 || file.getSize() > properties.getMaxPhotoBytes())
            throw invalid("照片超过大小限制 " + properties.getMaxPhotoBytes() + " 字节");
        byte[] bytes = readBytes(file);
        String type = normalizeMediaType(file.getContentType());
        validateImageSignature(type, bytes);
        validateDecodableImage(bytes, properties);
        return new SalesPhotoFile(bytes, type, sha256Hex(bytes));
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.SALES_EVIDENCE_INVALID, message, List.of());
    }

    private static String normalizeMediaType(String value) {
        String normalized = StringUtils.hasText(value) ? value.trim().toLowerCase() : "";
        if (!SUPPORTED_IMAGE_TYPES.contains(normalized)) throw invalid("照片只支持JPEG或PNG");
        return normalized;
    }

    private static void validateImageSignature(String mediaType, byte[] bytes) {
        boolean jpeg = bytes.length >= 3 && (bytes[0] & 0xff) == 0xff
                && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff;
        boolean png = bytes.length >= 8 && (bytes[0] & 0xff) == 0x89
                && bytes[1] == 0x50 && bytes[2] == 0x4e && bytes[3] == 0x47
                && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a;
        if (("image/jpeg".equals(mediaType) && !jpeg) || ("image/png".equals(mediaType) && !png)) {
            throw invalid("照片文件内容与媒体类型不一致");
        }
    }

    private static void validateDecodableImage(byte[] bytes, SalesEvidenceProperties properties) {
        ImageReader reader = null;
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) throw invalid("照片无法解码");
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid("照片不是可解码的JPEG或PNG");
            reader = readers.next();
            reader.setInput(input, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            long pixels = Math.multiplyExact((long) width, height);
            if (width < properties.getMinPhotoWidth() || height < properties.getMinPhotoHeight()) {
                throw invalid("照片分辨率过低，请重新拍摄清晰照片");
            }
            if (properties.getMaxPhotoPixels() <= 0 || pixels > properties.getMaxPhotoPixels()) {
                throw invalid("照片像素过大，请使用相机重新拍摄");
            }
            BufferedImage decoded = reader.read(0);
            if (decoded == null || decoded.getWidth() != width || decoded.getHeight() != height) {
                throw invalid("照片文件不完整，请重新拍摄");
            }
            decoded.flush();
        } catch (IOException | ArithmeticException error) {
            throw invalid("照片文件损坏或无法完整解码");
        } finally {
            if (reader != null) reader.dispose();
        }
    }

    private static byte[] readBytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException error) {
            throw new BusinessException(ErrorCode.SALES_EVIDENCE_STORAGE_FAILED,
                    "照片读取失败", List.of());
        }
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256不可用", error);
        }
    }

}
