package com.rigour.hr.application.port;

import com.rigour.hr.api.v1.model.WecomStaff.Numbers;
import com.rigour.hr.api.v1.model.WecomStaff.Page;
import com.rigour.hr.api.v1.model.WecomStaff.Verify;

/** Read-only HR projection. Mobile verification is authorized separately from staff paging. */
public interface WecomStaffReader {
    Page staff(String tenant, String department, long after, Long expected);
    Numbers numbers(String tenant, Verify request);
}
