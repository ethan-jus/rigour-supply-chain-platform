package com.rigour.analytics.infrastructure.persistence.scope;

/** 城市名单只取启用的销售部所有下级部门；地区关联用于映射原始订单的历史城市。 */
public final class OperatingCitySql {
    private OperatingCitySql() {}
    /** Selected sales department includes its descendants; authorization remains a separate intersection. */
    public static final String REGION_SCOPE = """
 IN (SELECT scoped_region.region_code FROM (
     SELECT #{regionCode} AS region_code
     UNION
     SELECT child.region_code AS region_code
     FROM bi_sales_contact_city_dim child
     JOIN bi_sales_contact_city_dim parent ON parent.tenant_id=child.tenant_id
     WHERE child.tenant_id=#{tenantId} AND parent.region_code=#{regionCode}
       AND (child.department_id=parent.department_id OR
         REPLACE(REPLACE(REPLACE(child.department_path,'[',','),']',','),' ','')
           LIKE CONCAT('%,',parent.department_id,',%'))
 ) scoped_region)
""";
    public static final String JDBC_REGION_SCOPE = REGION_SCOPE
            .replace("#{regionCode}", ":region").replace("#{tenantId}", ":tenant");

    /** Targets may be set at either level, so aggregate each visible ancestor independently. */
    public static final String TARGET_CITY_JOIN = """
 LEFT JOIN bi_sales_contact_city_dim target_leaf ON target_leaf.tenant_id=f.tenant_id
  AND target_leaf.region_code=f.region_code
 LEFT JOIN bi_sales_contact_city_dim target_city ON target_city.tenant_id=f.tenant_id
  AND (target_city.department_id=target_leaf.department_id OR
    REPLACE(REPLACE(REPLACE(target_leaf.department_path,'[',','),']',','),' ','')
      LIKE CONCAT('%,',target_city.department_id,',%'))
""";

    /** One display department per source city: national roots, or children of the selected department. */
    public static final String DISPLAY_CITY_JOIN = """
 LEFT JOIN (
   SELECT ranked.leaf_region_code, ranked.region_code, ranked.city_name
   FROM (
     SELECT leaf.region_code AS leaf_region_code,
            ancestor.region_code AS region_code,
            ancestor.city_name AS city_name,
            ROW_NUMBER() OVER (
              PARTITION BY leaf.region_code
              ORDER BY JSON_LENGTH(ancestor.department_path), ancestor.region_code
            ) AS rn
     FROM bi_sales_contact_city_dim leaf
     JOIN bi_sales_contact_city_dim ancestor
       ON ancestor.tenant_id=leaf.tenant_id
      AND (ancestor.department_id=leaf.department_id OR
           REPLACE(REPLACE(REPLACE(leaf.department_path,'[',','),']',','),' ','')
             LIKE CONCAT('%,',ancestor.department_id,',%'))
     WHERE leaf.tenant_id=#{tenantId}
       AND (#{regionCode} IS NULL OR ancestor.region_code=leaf.region_code OR
            (ancestor.region_code&lt;&gt;#{regionCode} AND ancestor.region_code""" + REGION_SCOPE + """
            ))
   ) ranked
   WHERE ranked.rn=1
 ) display_city ON display_city.leaf_region_code=""";
    public static final String DISPLAY_CITY_END = "\n";

    private static final String SALES_DEPARTMENTS = """
 FROM bi_source_hr_hr_department d
 JOIN bi_source_hr_hr_department p ON p.tenant_id=d.tenant_id AND p.id<>d.id AND REPLACE(REPLACE(REPLACE(d.department_path,'[',','),']',','),' ','') LIKE CONCAT('%,',p.id,',%')
 WHERE d.tenant_id=#{tenantId} AND d.deleted=0 AND d.status_code='ACTIVE'
   AND p.deleted=0 AND p.status_code='ACTIVE' AND p.department_name='销售部'
""";

    // Discover only previously unbound areas. A display-name change cannot move an existing ID.
    public static final String BIND_NEW_AREAS = """
INSERT INTO bi_operating_area_department (tenant_id,area_id,department_id)
SELECT a.tenant_id,a.id,COALESCE(MIN(CASE WHEN
 TRIM(TRAILING '市' FROM TRIM(a.area_name))=TRIM(TRAILING '市' FROM TRIM(d.department_name)) THEN d.id END),MIN(d.id))
FROM bi_source_crm_crm_customer_area a
JOIN (
 SELECT d.tenant_id,d.id,d.department_name
""" + SALES_DEPARTMENTS + """
) d ON a.tenant_id=UUID_TO_BIN(d.tenant_id)
LEFT JOIN bi_operating_area_department bound ON bound.tenant_id=a.tenant_id AND bound.area_id=a.id
WHERE a.deleted=0 AND a.status='ACTIVE' AND bound.area_id IS NULL
 AND (TRIM(TRAILING '市' FROM TRIM(a.area_name))=TRIM(TRAILING '市' FROM TRIM(d.department_name))
  OR (RIGHT(TRIM(a.area_name),1)='市'
   AND (RIGHT(TRIM(d.department_name),2)='战区' OR INSTR(d.department_name,'/')>0)
   AND LOCATE(CONCAT(',',TRIM(TRAILING '市' FROM TRIM(a.area_name)),','),
       CONCAT(',',REPLACE(TRIM(TRAILING '战区' FROM TRIM(d.department_name)),'/',','),','))>0))
GROUP BY a.tenant_id,a.id
HAVING COUNT(DISTINCT d.id)=1 OR COUNT(DISTINCT CASE WHEN
 TRIM(TRAILING '市' FROM TRIM(a.area_name))=TRIM(TRAILING '市' FROM TRIM(d.department_name)) THEN d.id END)=1
ON DUPLICATE KEY UPDATE department_id=bi_operating_area_department.department_id
""";

    public static final String SELECT = """
SELECT d.tenant_id,d.department_code,d.department_name,d.id,d.department_path,
 (SELECT CASE WHEN COUNT(*)=1 THEN MIN(a.area_code) END
    FROM bi_operating_area_department b
    JOIN bi_source_crm_crm_customer_area a ON a.tenant_id=b.tenant_id AND a.id=b.area_id
   WHERE b.tenant_id=UUID_TO_BIN(d.tenant_id) AND b.department_id=d.id AND a.deleted=0 AND a.status='ACTIVE')
""" + SALES_DEPARTMENTS;

    public static final String INSERT = """
INSERT INTO bi_sales_contact_city_dim
 (tenant_id,region_code,city_name,department_id,department_path,source_region_code)
""" + SELECT;
}
