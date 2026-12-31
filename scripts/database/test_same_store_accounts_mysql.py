"""在本机 MySQL 临时库验证逐账号归店，参数为本机测试库套接字、CRM 和订单测试库名。"""
import json
import re
import subprocess
import sys
import uuid
from pathlib import Path


def main(socket, crm, order):
    if not Path(socket).is_socket() or not all(re.fullmatch('[a-z0-9_]+_test[_a-z0-9]*', s)
                                               for s in (crm, order)):
        raise ValueError('仅支持本机测试库')
    folder = Path(__file__).parent
    attach = (folder / 'associate-unified-stores.sql').read_text()
    revoke = (folder / 'revoke-unified-stores.sql').read_text()
    temp = 't_' + uuid.uuid4().hex
    tenant = str(uuid.uuid4())

    def run(sql, reject=False):
        sql = sql.replace('rigour_crm', temp).replace('rigour_order', temp)
        cmd = ['mysql', '--no-defaults', '-NBr', '--skip-reconnect', '-uroot', '-S', socket]
        result = subprocess.run(cmd, input=sql, text=True, capture_output=True, timeout=20, check=False)
        if reject:
            assert result.returncode and 'ERROR 3819' in result.stderr, (result.stdout, result.stderr)
        else:
            assert not result.returncode, result.stderr
        return result.stdout.strip()

    def start(batch):
        return f"SET @tenant='{tenant}',@operator='test',@batch='{batch}';\n"

    batches = {}
    links = {}

    def bind(cid, previous=(), reject=False, drift='', batch=None):
        batch = batch or str(uuid.uuid4())
        row = f"INSERT INTO approved VALUES ({cid},1,'{cid:032X}',0,500,1,1,'同一实体分店门牌房间和配送电话核实一致');"
        others = ','.join(f"(500,{k},'{links[k]}','{k:032X}',1)" for k in previous)
        reviewed = 'INSERT INTO reviewed_same_store VALUES ' + others + ';' if others else ''
        sql = attach.replace('-- APPROVED_ROWS', row).replace('-- REVIEWED_SAME_STORE_ROWS', reviewed)
        sql = sql.replace('START TRANSACTION;', 'START TRANSACTION;\n' + drift + '\n')
        out = run(start(batch) + sql + '\n' + ('ROLLBACK;' if reject else 'COMMIT;'), reject)
        if not reject:
            assert json.loads(out) == ['checked',batch,1,1,12]
            batches[cid] = batch
            links[cid] = run(f"SELECT id FROM {temp}.crm_source_store_link WHERE customer_id={cid} AND status='ACTIVE';")
            assert str(uuid.UUID(links[cid])) == links[cid]

    def check(ids):
        rows = run(f"""SELECT JSON_ARRAY(o.customer_id,o.store_id,o.store_link_id,o.payable_amount,
                    o.paid_amount,o.region_code,o.owner_employee_code,o.revision,c.source_object_id)
               FROM {temp}.order_sales_order o LEFT JOIN {temp}.crm_source_store_link c
               ON c.id=o.store_link_id AND c.customer_id=o.customer_id AND c.status='ACTIVE'
               ORDER BY o.customer_id;""")
        assert [json.loads(line) for line in rows.splitlines()] == [
            [i,500 if i in ids else None,links[i] if i in ids else None,80,30,'R','U',1,
             'src'+str(i) if i in ids else None] for i in range(1,5)]

    if not __debug__:
        raise RuntimeError('必须启用断言')
    run('CREATE DATABASE '+temp+' CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;')
    try:
        tables = ['crm_customer','crm_store_master','crm_store_summary','crm_store_ownership',
                  'crm_source_binding','crm_source_store_link','crm_source_store_change',
                  'order_sales_order','order_customer_store_link']
        setup = [f'USE {temp};'] + [
            f"CREATE TABLE {t} LIKE {crm if t.startswith('crm') else order}.{t};" for t in tables]
        setup.append(f"""
        SET @x='{tenant}';
        INSERT INTO crm_store_master(id,tenant_id,name,address,admin_area_code,admin_area_version,
            area_resolution,created_by,updated_by,created_at,updated_at,record_status)
            VALUES(500,@x,'分店','地址','610100','V','RESOLVED','U','U',NOW(),NOW(),'ACTIVE');
        INSERT INTO crm_store_summary(tenant_id,store_id,updated_at,record_status,admin_area_code,admin_area_version,
            area_resolution,geo_region_code,province_code)
            VALUES(@x,500,NOW(),'ACTIVE','610100','V','RESOLVED','NW','610000');
        """)
        for i in range(1,5):
            setup.append(f"""
            SET @party=UUID_TO_BIN(UUID());
            INSERT INTO crm_customer(id,tenant_id,party_id,customer_code,customer_name)
                VALUES({i},@x,@party,'C{i}','历史客户{i}');
            INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,
                source_object_id,source_fields_json,source_payload_hash,source_code,source_status,target_type,
                target_id,synced_at,created_time,updated_time)
                VALUES(UNHEX('{i:032X}'),UUID_TO_BIN(@x),UUID_TO_BIN(@x),'DINGHUOBAO','CUSTOMER',
                'src{i}',JSON_OBJECT('clientGUID','src{i}'),REPEAT('x',64),'C{i}','A','PARTY',@party,NOW(),NOW(),NOW());
            INSERT INTO order_sales_order(id,tenant_id,order_no,customer_id,order_status_code,
                payable_amount,paid_amount,region_code,owner_employee_code)
                VALUES({i},@x,'S{i}',{i},'COMPLETED',80,30,'R','U');
            """)
        run('\n'.join(setup))
        bind(1)
        check([1])
        bind(2, reject=True)
        bind(2,[1],True,'UPDATE crm_source_store_link SET revision=2;')
        bind(2,[1],True,'UPDATE order_customer_store_link SET store_id=501;')
        bind(2,[1],True,"UPDATE crm_source_binding SET source_object_id='changed' WHERE source_object_id='src1';")
        bind(2,[1],True,'UPDATE crm_store_master SET revision=2;')
        check([1])
        bind(2,[1])
        bind(2,[1],True,batch=batches[2])
        bind(3,[2],True)
        check([1,2])
        bind(3,[1,2])
        check([1,2,3])
        run(start(batches[2])+revoke+'\nCOMMIT;')
        check([1,3])
        print('PASS same-store defaults, drift, conflicting branch, replay, complete account set and isolated rollback')
    finally:
        run('DROP DATABASE '+temp+';')


if __name__ == '__main__':
    main(*sys.argv[1:])
