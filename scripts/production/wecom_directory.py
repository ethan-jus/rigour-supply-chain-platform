"""CRM hourly reconciliation. Only publish a complete batch to the private RAM inbox."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import sys
import time
import uuid

from wecom_people import api, contacts, match, publish, require, sales_context, staff


def pending(get):
    result = set()
    seen = set()
    cursor = ''
    while True:
        require(cursor not in seen and len(seen) < 10000, 'handover cursor')
        seen.add(cursor)
        page = get('externalcontact/get_unassigned_list', {'cursor': cursor, 'page_size': 100})
        items = page.get('info') or []
        for item in items:
            row = (item['external_userid'], item['handover_userid'], item['dimission_time'])
            require(all(row) and row not in result and type(row[-1]) is int, 'handover row')
            result.add(row)
        if page['is_last'] is True:
            return sorted(result)
        cursor = page['next_cursor']
        require(page['is_last'] is False and cursor and items, 'handover incomplete')


def users(get):
    ids = [k.casefold() for k in get('externalcontact/get_follow_user_list')['follow_user']]
    directory = get('user/list', department_id=1, fetch_child=1)['userlist']
    found = {u['userid'].casefold(): (u['userid'], u['name'], u['status']) for u in directory}
    require(ids and len(set(ids)) == len(ids) and len(found) == len(directory), 'invalid roster')
    return {k: found[k] for k in sorted(ids)}


def signature(tenant, sales, context):
    # Only fingerprint fields used for matching. No plaintext phone numbers in the cache.
    follow, depts, users, root = context
    inputs = [tenant, os.environ['WECOM_CORP_ID'], os.environ['WECOM_AGENT_ID'], sales, root,
              sorted(follow),
              sorted((k, d['name'], d.get('parentid')) for k, d in depts.items()),
              sorted((u['userid'], u['name'], u['status'], sorted(u['department']))
                     for u in users.values())]
    return hashlib.sha256(json.dumps(inputs, separators=(',', ':')).encode()).hexdigest()


def verified_sales(tenant, sales, get, path, now):
    context = sales_context(get)
    key = signature(tenant, sales, context)
    if path.is_file():
        previous = json.loads(path.read_bytes())
        if previous['signature'] == key and 0 <= now - previous['verified'] < 12 * 3600:
            print('reused verified roster', len(previous['matches']), flush=True)
            return previous
    matches = match(sales, get, context=context)
    require(matches, 'no verified sales')
    return dict(signature=key, verified=now, matches=matches)


def collect(get, tenant):
    observed = int(time.time())
    rows = staff(tenant)
    test = os.environ.get('WECOM_TEST_EMPLOYEE_CODE')
    excluded = [r for r in rows if test and r[1] == test and r[2] == '测试打卡号']
    require(len(excluded) <= 1, 'test employee')
    sales = [r for r in rows if r not in excluded]
    cache = Path(os.environ['CRM_INBOX']).with_name('verified-sales.json')
    verified = verified_sales(tenant, sales, get, cache, observed)
    mapping = verified['matches']
    matched = {mapping[r[0]].casefold(): r for r in sales if r[0] in mapping}
    directory = users(get)
    require(matched and len(matched) == len(mapping) and matched.keys() <= directory.keys(),
            'missing employee')
    labels = {t['id']: g['group_name'] + ' / ' + t['name']
              for g in get('externalcontact/get_corp_tag_list', {})['tag_group']
              for t in g['tag'] if not t.get('deleted')}
    waiting = pending(get)
    accounts, follows = [], []
    with ThreadPoolExecutor(max_workers=3) as pool:
        tasks = {k: pool.submit(contacts, get, uid, details=True)
                 for k, (uid, _, _) in directory.items()}
        for k, (uid, name, status) in directory.items():
            row = matched.get(k)
            require(not row or status == 1, 'inactive seller')
            accounts.append(dict(uid=uid, name=row[2] if row else name, employee=row[0] if row else None,
                                 code=row[1] if row else None, department=row[4] if row else None,
                                 team=row[5] if row else None, enabled=status == 1))
            for key, item in tasks[k].result().items():
                c, f = item['external_contact'], item['follow_info']
                tags = [labels[t] for t in f.get('tag_id', []) if t in labels]
                follows.append(dict(uid=uid, external=key, added=f['createtime'], nickname=c.get('name'),
                                    avatar=c.get('avatar'), remark=f.get('remark'), tags=tags,
                                    description=f.get('description'), channel=f.get('add_way')))
    require(rows == staff(tenant) and directory == users(get)
            and verified['signature'] == signature(tenant, sales, sales_context(get)),
            'roster changed')
    require(waiting == pending(get), 'handover changed')
    if verified['verified'] == observed:
        publish(verified, cache)
    return dict(tenant=str(uuid.UUID(tenant)), company=os.environ['WECOM_CORP_ID'], observed=observed,
                excludedTestCode=test if excluded else None, accounts=accounts, follows=follows,
                pending=[dict(external=e, uid=u, leftAt=d) for e, u, d in waiting])


if __name__ == '__main__':
    try:
        batch = collect(api(), os.environ['WECOM_TENANT_ID'])
        publish(batch, Path(os.environ['CRM_INBOX']))
        print('complete', batch['observed'], len(batch['accounts']), len(batch['follows']), len(batch['pending']))
    except Exception as exc:
        reason = 'mobile quota' if str(exc) == 'user/getuserid error 45009' else type(exc).__name__
        print('collection failed', reason, file=sys.stderr)
        sys.exit(1)
