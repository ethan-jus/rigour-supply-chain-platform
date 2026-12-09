package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.model.SalesFieldworkEvidenceModels.*;
import com.rigour.sales.application.port.out.SalesFieldworkEvidenceRepository;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository;
import com.rigour.shared.core.exception.RequestValidationException;
import org.springframework.stereotype.Service;
import java.util.*;
import java.time.LocalDate;
import com.rigour.sales.application.port.out.*;
import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation;

@Service
public class SalesFieldworkEvidenceService {
    private final SalesFieldworkEvidenceRepository repository;
    private final SalesWorkAttendanceRepository days;
    private final SalesFieldworkService fieldwork;
    private final SalesFieldworkRepository profiles;
    private final FieldworkDirectory directory;
    private final SalesManagementDirectory people;
    private final PunchDeviceRegistry deviceReview;
    public SalesFieldworkEvidenceService(SalesFieldworkEvidenceRepository repository, SalesWorkAttendanceRepository days,
            SalesFieldworkService fieldwork, SalesFieldworkRepository profiles, FieldworkDirectory directory,
            SalesManagementDirectory people, PunchDeviceRegistry deviceReview) {
        this.repository=repository; this.days=days; this.fieldwork=fieldwork; this.profiles=profiles;
        this.directory=directory; this.people=people; this.deviceReview=deviceReview;
    }

    private UUID deviceAccess(UUID profile) {
        UUID tenant=SalesWorkContextService.requireTenantCaller().tenantId();
        fieldwork.requireProfile(profile,SalesManagementScope.FIELDWORK_READ);
        fieldwork.requireProfile(profile,"sales:risk:read");
        return tenant;
    }

    public DeviceEvidence devices(UUID profile, UUID day) {
        UUID tenant=deviceAccess(profile);
        var workDay=days.findWorkDay(tenant,profile,day).orElseThrow(()->new RequestValidationException("当日作业不存在"));
        return devices(tenant,profile,day,workDay.businessDate());
    }

    public DeviceEvidence devicesOnDate(UUID profile, LocalDate date) {
        UUID tenant=deviceAccess(profile);
        UUID day=days.findWorkDay(tenant,profile,date).map(SalesWorkAttendanceRepository.WorkDaySnapshot::id).orElse(null);
        return devices(tenant,profile,day,date);
    }

    private DeviceEvidence devices(UUID tenant, UUID profile, UUID day, LocalDate date) {
        var code=profiles.profileEmployeeCode(tenant,profile).orElse(null);
        var events=day==null?List.<DeviceEvent>of():repository.devices(tenant,profile,day);
        var refs=events.stream().map(DeviceEvent::installationReference).filter(Objects::nonNull).distinct().toList();
        String comparison=refs.size()>1?"DIFFERENT":events.isEmpty()||events.stream().anyMatch(e->e.installationReference()==null)?"UNKNOWN":"SAME";
        var usual=repository.currentUsual(tenant,profile).orElse(null);
        List<DeviceLogin> logins=List.of();
        boolean available=code!=null;
        try {
            if (available) logins=directory.deviceLogins(tenant,new WorkbenchInstallation.LoginQuery(code,date)).stream()
                    .map(e->new DeviceLogin(e.occurredAt(),e.deviceNumber())).toList();
        } catch (org.springframework.web.client.RestClientException | IllegalStateException failure) {
            available=false;
        }
        return new DeviceEvidence(day,"NOT_OBTAINED",usual==null?"OBSERVING":"REGISTERED",comparison,events,usual,logins,available);
    }

    public void confirm(UUID profile, UUID punch, ConfirmDevice command) {
        UUID tenant=deviceAccess(profile);
        fieldwork.requireProfile(profile,"sales:risk:write");
        if (command==null) throw new RequestValidationException("请填写核实依据");
        deviceReview.confirm(tenant,profile,punch,SalesWorkContextService.requireTenantCaller().userId(),command.reason(),command.previousNumber());
    }

    public DeviceComparison compare(UUID profile, UUID punch) {
        UUID tenant=deviceAccess(profile);
        var subject=repository.punch(tenant,punch).filter(p->p.profile().equals(profile))
                .orElseThrow(()->new RequestValidationException("打卡记录不存在"));
        var peer=Optional.ofNullable(subject.related()).flatMap(id->repository.punch(tenant,id)).orElse(null);
        var visible=fieldwork.access(SalesManagementScope.FIELDWORK_READ).intersect(fieldwork.access("sales:risk:read"));
        boolean restricted=peer!=null && !visible.allows(peer.code());
        if (restricted) peer=null;
        var caller=SalesWorkContextService.requireTenantCaller();
        var location=caller.permissions().contains("sales:location:sensitive:read")?fieldwork.access("sales:location:sensitive:read"):
                new SalesManagementDirectory.Access(false,Set.of());
        var codes=new LinkedHashSet<String>();
        if (subject.code()!=null) codes.add(subject.code());
        if (peer!=null && peer.code()!=null) codes.add(peer.code());
        var names=new HashMap<String,String>();
        if (!codes.isEmpty()) for (var employee:people.identities(caller,List.copyOf(codes))) names.put(employee.employeeCode(),employee.employeeName());
        return new DeviceComparison(display(subject,names,location),peer==null?null:display(peer,names,location),restricted);
    }

    private RelatedPunch display(SalesFieldworkEvidenceRepository.PunchRecord p, Map<String,String> names, SalesManagementDirectory.Access location) {
        boolean sensitive=location.allows(p.code());
        return new RelatedPunch(p.profile(),p.id(),names.getOrDefault(p.code(),p.code()),p.number(),p.action(),p.occurred(),p.received(),
                sensitive && p.photo(),sensitive?p.longitude():null,sensitive?p.latitude():null);
    }
    public VisitHistory history(UUID visit,int page,int size,boolean throughVisit,boolean fromFieldwork) {
        var caller=SalesWorkContextService.requireTenantCaller();
        String menu = fromFieldwork ? SalesManagementScope.FIELDWORK_READ : SalesManagementScope.VISIT_RECORD_READ;
        var visible = fieldwork.access(menu).intersect(fieldwork.access("sales:risk:read"));
        fieldwork.requireVisibleVisit(caller.tenantId(), visit, visible, menu);
        if(page<1||page>100000||size<1||size>50) throw new RequestValidationException("分页条件无效");
        var current=repository.capture(caller.tenantId(),visit).orElseThrow(()->new RequestValidationException("拜访不存在"));
        return repository.history(caller.tenantId(),current,visible,page,size,throughVisit);
    }
}
