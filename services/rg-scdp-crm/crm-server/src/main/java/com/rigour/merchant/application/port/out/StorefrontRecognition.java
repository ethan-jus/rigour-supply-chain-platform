package com.rigour.merchant.application.port.out;

import com.rigour.merchant.application.service.StorefrontPhoto;

public interface StorefrontRecognition {
    enum Decision { MATCH, MISMATCH, UNREADABLE, INVALID_NAME, UNAVAILABLE }
    record Result(Decision decision, String reason) {
        public static Result unavailable(String reason) { return new Result(Decision.UNAVAILABLE, reason); }
        public static Result missingPhoto() { return new Result(Decision.UNREADABLE, "请上传一张能看清完整门店名称的门头照片"); }
    }
    Result recognize(String name, StorefrontPhoto photo);
}
