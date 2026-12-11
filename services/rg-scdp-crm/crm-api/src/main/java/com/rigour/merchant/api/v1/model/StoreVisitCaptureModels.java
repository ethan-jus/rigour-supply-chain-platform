package com.rigour.merchant.api.v1.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** 销售采集保留原始证据，CRM 持有正式拜访和有效性；不复制门店主档。 */
public final class StoreVisitCaptureModels {
    private StoreVisitCaptureModels() {}
    public record Policy(String id, int radiusMeters, int minimumDwellMinutes, int requiredPhotoCount,
            boolean recordingEnabled, int minimumRecordingSeconds, int maximumClipGapSeconds,
            boolean aiAsrEnabled, boolean aiRelevanceEnabled, boolean aiDuplicateEnabled,
            BigDecimal aiAutoConfirmThreshold, CaptureRules captureRules) {
        public Policy { if (captureRules == null) captureRules = CaptureRules.legacy(); }
        public Policy(String id, int radiusMeters, int minimumDwellMinutes, int requiredPhotoCount,
                boolean recordingEnabled, int minimumRecordingSeconds, int maximumClipGapSeconds,
                boolean aiAsrEnabled, boolean aiRelevanceEnabled, boolean aiDuplicateEnabled, BigDecimal aiAutoConfirmThreshold) {
            this(id,radiusMeters,minimumDwellMinutes,requiredPhotoCount,recordingEnabled,minimumRecordingSeconds,maximumClipGapSeconds,aiAsrEnabled,aiRelevanceEnabled,aiDuplicateEnabled,aiAutoConfirmThreshold,CaptureRules.legacy());
        }
        public Policy(String id,int radiusMeters) {
            this(id,radiusMeters,0,1,false,0,30,false,false,false,null);
        }
    }
    public record CaptureRules(boolean requireLocationOnOpen, Integer maximumLocationAccuracyMeters,
            boolean automaticRecording, boolean allowPhotoImport, boolean allowRecordingImport, Boolean automaticCheckout, Integer automaticCheckoutRadiusMeters, Boolean requireVoiceEnrollment, Integer maximumNoSpeechPercent, Boolean enforceNoSpeechLimit) {
        public CaptureRules(boolean requireLocationOnOpen, Integer maximumLocationAccuracyMeters,
                boolean automaticRecording, boolean allowPhotoImport, boolean allowRecordingImport,
                Boolean automaticCheckout, Integer automaticCheckoutRadiusMeters, Boolean requireVoiceEnrollment,
                Integer maximumNoSpeechPercent) {
            this(requireLocationOnOpen, maximumLocationAccuracyMeters, automaticRecording, allowPhotoImport,
                    allowRecordingImport, automaticCheckout, automaticCheckoutRadiusMeters, requireVoiceEnrollment,
                    maximumNoSpeechPercent, null);
        }
        public CaptureRules(boolean requireLocationOnOpen, Integer maximumLocationAccuracyMeters,
                boolean automaticRecording, boolean allowPhotoImport, boolean allowRecordingImport,
                Boolean automaticCheckout, Integer automaticCheckoutRadiusMeters, Boolean requireVoiceEnrollment) {
            this(requireLocationOnOpen, maximumLocationAccuracyMeters, automaticRecording, allowPhotoImport,
                    allowRecordingImport, automaticCheckout, automaticCheckoutRadiusMeters, requireVoiceEnrollment, null);
        }
        public CaptureRules(boolean requireLocationOnOpen,Integer maximumLocationAccuracyMeters,
                boolean automaticRecording,boolean allowPhotoImport,boolean allowRecordingImport,Boolean automaticCheckout,
                Integer automaticCheckoutRadiusMeters) {
            this(requireLocationOnOpen,maximumLocationAccuracyMeters,automaticRecording,allowPhotoImport,allowRecordingImport,
                    automaticCheckout,automaticCheckoutRadiusMeters,null);
        }
        public CaptureRules { if (automaticCheckout == null) automaticCheckout = false; }
        public int checkoutRadius(int arrivalRadius) { return automaticCheckoutRadiusMeters == null ? arrivalRadius : automaticCheckoutRadiusMeters; }
        public CaptureRules(boolean requireLocationOnOpen,Integer maximumLocationAccuracyMeters,
                boolean automaticRecording,boolean allowPhotoImport,boolean allowRecordingImport,Boolean automaticCheckout) {
            this(requireLocationOnOpen,maximumLocationAccuracyMeters,automaticRecording,allowPhotoImport,allowRecordingImport,automaticCheckout,null);
        }
        public CaptureRules(boolean requireLocationOnOpen,Integer maximumLocationAccuracyMeters,
                boolean automaticRecording,boolean allowPhotoImport,boolean allowRecordingImport) {
            this(requireLocationOnOpen,maximumLocationAccuracyMeters,automaticRecording,allowPhotoImport,allowRecordingImport,false);
        }
        public static CaptureRules legacy() { return new CaptureRules(false,null,false,false,false); }
    }
    public record Context(String visitId,String storeId,String ownershipId,String employeeCode,
            String captureRef,String policyId,Instant checkedInAt,String storeName,String address,
            BigDecimal longitude,BigDecimal latitude,String coordinateSystem,BigDecimal distanceMeters,long revision,String status,
            Policy policy) {
        public Context(String visitId,String storeId,String ownershipId,String employeeCode,
                String captureRef,String policyId,Instant checkedInAt,String storeName,String address,
                BigDecimal longitude,BigDecimal latitude,String coordinateSystem,BigDecimal distanceMeters,long revision,String status) {
            this(visitId,storeId,ownershipId,employeeCode,captureRef,policyId,checkedInAt,storeName,address,
                    longitude,latitude,coordinateSystem,distanceMeters,revision,status,null);
        }
    }
    /** Server-verified raw evidence. The sender cannot decide CRM business effectiveness. */
    public record Evidence(String tenantId,String storeId,String ownershipId,String visitId,
            String captureRef,String employeeCode,String policyId,long revision,Instant checkedAt,
            Instant checkedInAt,Instant checkedOutAt,Instant submittedAt,String contactOutcome,String resultSummary,
            long verifiedPhotoCount,Long verifiedRecordingDurationMs,String recordingEvidenceStatus,
            String aiRecommendation,BigDecimal aiConfidenceScore,boolean aiResultAdopted,StoreVisitFieldworkModels.Accepted fieldwork,Instant cancelledAt,String cancellationReason,String transcriptionStatus,String interruptionReason,Long silentDurationMs,Long voiceMeasuredMs,Long noSpeechMs) {
        public Evidence(String tenantId,String storeId,String ownershipId,String visitId,String captureRef,String employeeCode,String policyId,long revision,Instant checkedAt,
                Instant checkedInAt,Instant checkedOutAt,Instant submittedAt,String contactOutcome,String resultSummary,long verifiedPhotoCount,Long verifiedRecordingDurationMs,String recordingEvidenceStatus,
                String aiRecommendation,BigDecimal aiConfidenceScore,boolean aiResultAdopted,StoreVisitFieldworkModels.Accepted fieldwork,Instant cancelledAt,String cancellationReason,String transcriptionStatus,String interruptionReason) {
            this(tenantId,storeId,ownershipId,visitId,captureRef,employeeCode,policyId,revision,checkedAt,checkedInAt,checkedOutAt,submittedAt,contactOutcome,resultSummary,verifiedPhotoCount,verifiedRecordingDurationMs,recordingEvidenceStatus,aiRecommendation,aiConfidenceScore,aiResultAdopted,fieldwork,cancelledAt,cancellationReason,transcriptionStatus,interruptionReason,null,null,null);
        }
        public Evidence(String tenantId,String storeId,String ownershipId,String visitId,String captureRef,String employeeCode,String policyId,long revision,Instant checkedAt,
                Instant checkedInAt,Instant checkedOutAt,Instant submittedAt,String contactOutcome,String resultSummary,long verifiedPhotoCount,Long verifiedRecordingDurationMs,String recordingEvidenceStatus,
                String aiRecommendation,BigDecimal aiConfidenceScore,boolean aiResultAdopted,StoreVisitFieldworkModels.Accepted fieldwork) {
            this(tenantId,storeId,ownershipId,visitId,captureRef,employeeCode,policyId,revision,checkedAt,checkedInAt,checkedOutAt,submittedAt,contactOutcome,resultSummary,verifiedPhotoCount,verifiedRecordingDurationMs,recordingEvidenceStatus,aiRecommendation,aiConfidenceScore,aiResultAdopted,fieldwork,null,null,null,null);
        }
        public Evidence(String tenantId,String storeId,String ownershipId,String visitId,String captureRef,String employeeCode,String policyId,long revision,Instant checkedAt,
                Instant checkedInAt,Instant checkedOutAt,Instant submittedAt,String contactOutcome,String resultSummary,long verifiedPhotoCount,Long verifiedRecordingDurationMs,String recordingEvidenceStatus,
                String aiRecommendation,BigDecimal aiConfidenceScore,boolean aiResultAdopted) {
            this(tenantId,storeId,ownershipId,visitId,captureRef,employeeCode,policyId,revision,checkedAt,checkedInAt,checkedOutAt,submittedAt,contactOutcome,resultSummary,verifiedPhotoCount,verifiedRecordingDurationMs,recordingEvidenceStatus,aiRecommendation,aiConfidenceScore,aiResultAdopted,null);
        }
    }
}
