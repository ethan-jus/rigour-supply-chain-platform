-- Only replace the V37 type whitelist. Refuse unexpected schemas before any DDL.
SELECT COUNT(*), MIN(tc.CONSTRAINT_NAME) INTO @email_count, @email_check
FROM information_schema.TABLE_CONSTRAINTS tc
JOIN information_schema.CHECK_CONSTRAINTS cc
  ON cc.CONSTRAINT_SCHEMA=tc.CONSTRAINT_SCHEMA AND cc.CONSTRAINT_NAME=tc.CONSTRAINT_NAME
WHERE tc.TABLE_SCHEMA=DATABASE() AND tc.TABLE_NAME='crm_contact_method'
  AND tc.CONSTRAINT_TYPE='CHECK' AND tc.ENFORCED='YES'
  -- Match the entire expression, allowing MySQL formatting outside literals only.
  AND REGEXP_LIKE(REPLACE(cc.CHECK_CLAUSE, CONCAT(CHAR(92),CHAR(39)),CHAR(39)),
      CONCAT('^[[:space:](]*`?method_type`?[[:space:]]+[iI][nN][[:space:]]*[(][[:space:]]*',
             '(_utf8(mb[34])?)?''PHONE''[[:space:]]*,[[:space:]]*',
             '(_utf8(mb[34])?)?''WECHAT_HINT''[[:space:]]*[)][[:space:])]*$'), 'c');

SET @email_ddl = IF(@email_count=1,
    CONCAT('ALTER TABLE crm_contact_method DROP CHECK `',REPLACE(@email_check,'`','``'),
           '`, ADD CONSTRAINT ck_contact_method_type CHECK (method_type IN (''PHONE'',''WECHAT_HINT'',''EMAIL''))'),
    'ABORT_EXPECTED_EXACTLY_ONE_V37_CONTACT_METHOD_TYPE_CHECK');
PREPARE email_change FROM @email_ddl;
EXECUTE email_change;
DEALLOCATE PREPARE email_change;
