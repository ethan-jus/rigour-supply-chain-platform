"""生产经营大屏定时采集。仅保留 HR 在岗销售键、客户本轮局部序号与添加日，任何不完整分页均拒绝替换。"""
import collections
import datetime
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

ZONE = datetime.timezone(datetime.timedelta(hours=8))


def require(ok, message):
    if not ok:
        raise ValueError(message)


def call(path, body=None, **params):
    url = 'https://qyapi.weixin.qq.com/cgi-bin/' + path + '?' + urllib.parse.urlencode(params)
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data, {'Content-Type': 'application/json'})
    with urllib.request.urlopen(req, timeout=18) as reply:
        result = json.load(reply)
    require(result.get('errcode') == 0, path + ' error ' + str(result.get('errcode')))
    return result


def api():
    require(os.environ['WECOM_CORP_ID'] == os.environ['EXPECTED_CORP_ID'], 'unexpected company')
    token = call('gettoken', corpid=os.environ['WECOM_CORP_ID'],
                 corpsecret=os.environ.pop('WECOM_APP_SECRET'))['access_token']

    def get(path, body=None, **params):
        return call(path, body, access_token=token, **params)

    aid = os.environ['WECOM_AGENT_ID']
    app = get('agent/get', agentid=aid)
    require(app.get('close') == 0 and str(app['agentid']) == aid
            and app['name'] == '瑞盖供应链客户管理', 'unexpected app')
    return get

def staff(tenant):
    # 从 HR 在岗销售部门取数。固定查询、只读事务、复用本机 HR 凭据。
    sql = f"""
    START TRANSACTION READ ONLY;
    WITH RECURSIVE dep AS (
      SELECT tenant_id,id,department_name,0 AS depth FROM hr_department
      WHERE tenant_id='{uuid.UUID(tenant)}' AND deleted=0 AND status_code='ACTIVE'
        AND department_name='销售部'
      UNION ALL
      SELECT d.tenant_id,d.id,d.department_name,p.depth+1
      FROM hr_department d JOIN dep p ON d.tenant_id=p.tenant_id AND d.parent_id=p.id
      WHERE d.deleted=0 AND d.status_code='ACTIVE' AND p.depth<12
    )
    SELECT JSON_ARRAY(CAST(e.id AS CHAR),e.employee_code,e.employee_name,e.mobile,
        CAST(d.id AS CHAR),d.department_name,
        EXISTS (SELECT 1 FROM hr_employee_assignment a WHERE a.tenant_id=e.tenant_id
          AND a.employee_code=e.employee_code AND a.department_id=d.id
          AND a.effective_to IS NULL AND a.effective_from<=UTC_TIMESTAMP(6)))
    FROM hr_employee e JOIN dep d ON d.tenant_id=e.tenant_id AND d.id=e.department_id
    WHERE d.depth>0 AND e.deleted=0 AND e.employment_status='ACTIVE'
      AND (e.leave_date IS NULL OR e.leave_date>UTC_TIMESTAMP())
      AND (e.entry_date IS NULL OR e.entry_date<=UTC_TIMESTAMP()) ORDER BY e.id;
    ROLLBACK;"""
    command = ['docker', 'exec', '-i', 'rigour-runtime-mysql-1', 'sh', '-ec',
               'read -r MYSQL_PWD; export MYSQL_PWD; exec mysql -h rigour-runtime-mysql-1 -NBr --default-character-set=utf8mb4 -u "$1" rigour_hr',
               'mysql', os.environ['DB_USERNAME']]
    rows = subprocess.run(command, input=os.environ['DB_PASSWORD']+'\n'+sql,
                          text=True, capture_output=True, check=True, timeout=25)
    result = [json.loads(line) for line in rows.stdout.splitlines()]
    require(result and len({r[0] for r in result}) == len(result), 'ambiguous roster')
    return result


def departed_staff(tenant):
    # 只读查询 HR 离职员工姓名与原所属部门（不含手机号），用于离职待分配客户归属原员工。
    sql = f"""
    START TRANSACTION READ ONLY;
    SELECT JSON_ARRAY(e.employee_code, e.employee_name,
        CAST(e.department_id AS CHAR), COALESCE(d.department_name, ''),
        COALESCE(DATE_FORMAT(e.leave_date, '%Y-%m-%d'), ''))
    FROM hr_employee e
    LEFT JOIN hr_department d ON d.tenant_id = e.tenant_id AND d.id = e.department_id
    WHERE e.tenant_id = '{uuid.UUID(tenant)}' AND e.deleted = 0
      AND (e.employment_status <> 'ACTIVE' OR e.leave_date IS NOT NULL)
    ORDER BY e.leave_date DESC, e.id DESC;
    ROLLBACK;"""
    command = ['docker', 'exec', '-i', 'rigour-runtime-mysql-1', 'sh', '-ec',
               'read -r MYSQL_PWD; export MYSQL_PWD; exec mysql -h rigour-runtime-mysql-1 -NBr --default-character-set=utf8mb4 -u "$1" rigour_hr',
               'mysql', os.environ['DB_USERNAME']]
    rows = subprocess.run(command, input=os.environ['DB_PASSWORD'] + '\n' + sql,
                          text=True, capture_output=True, check=True, timeout=25)
    return [json.loads(line) for line in rows.stdout.splitlines()]

def display_matches(label, name, city):
    # 支持“深圳张三”“深圳-张三”“张三 138…”等。不可按姓名子串匹配。
    parts = re.findall(r'[\u4e00-\u9fff]+', label)
    return name in parts or city + name in parts


def sales_context(get):
    follow = {x.casefold() for x in get('externalcontact/get_follow_user_list')['follow_user']}
    depts = {x['id']: x for x in get('department/list')['department']}
    root, = [i for i, d in depts.items() if d['name'] == '销售中心']
    directory = get('user/list', department_id=root, fetch_child=1)['userlist']
    users = {x['userid'].casefold(): x for x in directory}
    allowed = set(get('agent/get', agentid=os.environ['WECOM_AGENT_ID'])['allow_partys']['partyid'])
    require(root in allowed or 1 in allowed, 'application scope gap')
    require(len(users) == len(directory) and users, 'ambiguous directory')
    return follow, depts, users, root


def expand_multi_accounts(rows, base_matches, context):
    follow, depts, users, root = context
    names = collections.Counter((r[2], r[4]) for r in rows)
    normalized = {}
    claimed = {}
    for eid, raw in base_matches.items():
        uids = [raw] if isinstance(raw, str) else list(raw)
        clean = []
        for uid in uids:
            k = uid.casefold()
            u = users.get(k)
            require(u and u['status'] == 1 and k in follow, 'invalid cached account')
            require(k not in claimed or claimed[k] == eid, 'duplicate employee')
            if k not in claimed:
                claimed[k] = eid
                clean.append(u['userid'])
        if clean:
            normalized[eid] = clean
    result = {}
    for eid, code, name, phone, did, dept, ok in rows:
        uids = list(normalized.get(eid, []))
        if ok and name and names[name, did] == 1:
            city = re.sub('(市|战区)$', '', dept).replace('/', ' ')

            def same_department(user):
                return any(depts.get(i, {}).get('name') == city + '事业部'
                           and depts[i]['parentid'] == root for i in user['department'])

            existing = {x.casefold() for x in uids}
            extras = sorted(
                (u['userid'] for k, u in users.items()
                 if u['status'] == 1 and k in follow and same_department(u)
                 and display_matches(u['name'], name, city)
                 and claimed.get(k) in (None, eid) and k not in existing),
                key=str.casefold,
            )
            for uid in extras:
                claimed[uid.casefold()] = eid
                uids.append(uid)
        if uids:
            result[eid] = uids
    all_uids = [u.casefold() for uids in result.values() for u in uids]
    require(len(set(all_uids)) == len(all_uids), 'duplicate employee')
    return result


def match_accounts(rows, get, *, context=None):
    ctx = context or sales_context(get)
    follow, depts, users, root = ctx
    mobiles = collections.Counter(r[3] for r in rows if r[3])
    primary = {}
    for eid, code, name, phone, did, dept, ok in rows:
        if not ok or not name or (phone and mobiles[phone] != 1):
            continue
        city = re.sub('(市|战区)$', '', dept).replace('/', ' ')

        def same_department(user):
            return any(depts.get(i, {}).get('name') == city + '事业部'
                       and depts[i]['parentid'] == root for i in user['department'])

        if re.fullmatch('1[3-9][0-9]{9}', phone or ''):
            try:
                key = get('user/getuserid', {'mobile': phone})['userid'].casefold()
            except ValueError as exc:
                if str(exc) not in ('user/getuserid error 60111', 'user/getuserid error 46004'):
                    raise
                key = None
            u = users.get(key) if key else None
            if u and u['status'] == 1 and key in follow and name in u['name'] and same_department(u):
                primary[eid] = [u['userid']]
    matches = expand_multi_accounts(rows, primary, ctx)
    total_uids = sum(len(v) for v in matches.values())
    print('sales', len(rows), 'matched', len(matches), 'accounts', total_uids, flush=True)
    return matches


def match(rows, get, *, context=None):
    follow, depts, users, root = context or sales_context(get)
    mobiles = collections.Counter(r[3] for r in rows if r[3])
    names = collections.Counter((r[2], r[4]) for r in rows)
    matches = {}
    fallback = 0
    for eid, code, name, phone, did, dept, ok in rows:
        if not ok or not name or (phone and mobiles[phone] != 1):
            continue
        city = re.sub('(市|战区)$', '', dept).replace('/', ' ')

        def same_department(user):
            return any(depts.get(i, {}).get('name') == city + '事业部'
                       and depts[i]['parentid'] == root for i in user['department'])

        key = None
        if re.fullmatch('1[3-9][0-9]{9}', phone or ''):
            try:
                key = get('user/getuserid', {'mobile': phone})['userid'].casefold()
            except ValueError as exc:
                if str(exc) not in ('user/getuserid error 60111', 'user/getuserid error 46004'):
                    raise
        if key is None:
            # 姓名与部门两侧唯一。显示名只接受完整中文姓名，允许前后附非中文装饰。
            candidates = [k for k, u in users.items() if same_department(u)
                          and display_matches(u['name'], name, city)]
            if names[name, did] != 1 or len(candidates) != 1:
                continue
            key, = candidates
            fallback += 1
        u = users.get(key)
        if (u and u['status'] == 1 and key in follow and name in u['name']
                and same_department(u)):
            matches[eid] = u['userid']
    require(len(set(matches.values())) == len(matches), 'duplicate employee')
    print('sales', len(rows), 'matched', len(matches), 'fallback candidates', fallback, flush=True)
    return matches


def contacts(get, uid, *, details=False):
    def listing():
        try:
            ids = get('externalcontact/list', userid=uid)['external_userid']
        except ValueError as exc:
            if str(exc) != 'externalcontact/list error 84061':
                raise
            batch = get('externalcontact/batch/get_by_user', {'userid_list': [uid], 'limit': 100})
            require(batch.get('external_contact_list') == [] and not batch.get('next_cursor'), 'zero unconfirmed')
            return set()
        require(isinstance(ids, list) and all(type(k) is str and k for k in ids), 'invalid list')
        return set(ids)

    for _ in range(2):
        expected = listing()
        seen = set()
        rows = {}
        cursor = ''
        while expected:
            require(cursor not in seen and len(seen) <= len(expected), 'invalid cursor')
            seen.add(cursor)
            body = {'userid_list': [uid], 'limit': 100}
            if cursor:
                body['cursor'] = cursor
            page = get('externalcontact/batch/get_by_user', body)
            for item in page['external_contact_list']:
                key = item['external_contact']['external_userid']
                info = item['follow_info']
                stamp = info['createtime']
                require(info['userid'].casefold() == uid.casefold() and type(stamp) is int
                        and 1250000000 < stamp <= time.time() + 60, 'unexpected relation')
                value = item if details else stamp
                require(rows.setdefault(key, value) == value, 'conflicting relation')
            cursor = page.get('next_cursor') or ''
            if not cursor:
                break
        if expected == rows.keys() == listing():
            return rows
    raise ValueError('unstable contact list')


def collect(get, tenant):
    observed = int(time.time())
    rows = staff(tenant)
    # 只排除本企业明确指定的测试账号。工号复用或名称变化时不误排正式员工。
    test_code = os.environ.get('WECOM_TEST_EMPLOYEE_CODE')
    excluded = [r for r in rows if test_code and r[1] == test_code and r[2] == '测试打卡号']
    require(len(excluded) <= 1, 'ambiguous test account')
    sales = [r for r in rows if r not in excluded]
    roster = match(sales, get)
    require(roster, 'no verified sales')
    indices = {}
    sellers = []
    from concurrent.futures import ThreadPoolExecutor
    with ThreadPoolExecutor(max_workers=3) as pool:
        tasks = {eid: pool.submit(contacts, get, uid) for eid, uid in roster.items()}
        for eid, code, _, _, did, _, _ in sales:
            if eid not in roster:
                continue
            days = collections.defaultdict(list)
            for key, timestamp in tasks[eid].result().items():
                day = datetime.datetime.fromtimestamp(timestamp, ZONE).date().isoformat()
                days[day].append(indices.setdefault(key, len(indices)))
            sellers.append(dict(id=eid, department=did, code=code, days=days))
            if len(sellers) % 20 == 0:
                print('processed', len(sellers), flush=True)
    require(staff(tenant) == rows, 'HR roster changed')
    active = {u['userid'].casefold() for u in get('user/list', department_id=next(
        d['id'] for d in get('department/list')['department'] if d['name'] == '销售中心'),
        fetch_child=1)['userlist'] if u['status'] == 1}
    follow = {v.casefold() for v in get('externalcontact/get_follow_user_list')['follow_user']}
    require({uid.casefold() for uid in roster.values()} <= active & follow, 'authorization changed')
    result = dict(tenant=str(uuid.UUID(tenant)), observed=observed, sellers=sellers)
    if excluded:
        result['excludedTestCode'] = test_code
    return result

def publish(snapshot, path):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode='w', delete=False) as out:
        try:
            json.dump(snapshot, out, separators=(',', ':'))
            out.flush()
            os.fsync(out.fileno())
            os.replace(out.name, path)
        finally:
            Path(out.name).unlink(missing_ok=True)


if __name__ == '__main__':
    try:
        result = collect(api(), os.environ['WECOM_TENANT_ID'])
        publish(result, Path(os.environ['REACH_FILE']))
        print('published', result['observed'], len(result['sellers']))
    except Exception as exc:
        # 避免向日志写入请求 URL、认证、成员或客户信息。
        print('collection failed', type(exc).__name__, file=sys.stderr)
        sys.exit(1)
