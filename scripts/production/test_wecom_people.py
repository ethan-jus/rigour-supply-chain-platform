import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import wecom_people as sync


class PeopleTest(unittest.TestCase):
    row = ['7', 'code', '张三', '13800000000', '8', '深圳市', 1]

    def api(self, mobile=None, names=('深圳张三',), city='深圳'):
        def get(path, body=None, **kwargs):
            if path == 'user/getuserid':
                if mobile:
                    return {'userid': mobile}
                raise ValueError('user/getuserid error 46004')
            users = [dict(userid=str(i), name=n, status=1, department=[3]) for i, n in enumerate(names)]
            return {'externalcontact/get_follow_user_list': {'follow_user': ['0', '1']},
                    'department/list': {'department': [dict(id=2, name='销售中心'),
                                                         dict(id=3, name=city+'事业部', parentid=2)]},
                    'agent/get': {'allow_partys': {'partyid': [1]}},
                    'user/list': {'userlist': users}}[path]
        return get

    @patch.dict(os.environ, WECOM_AGENT_ID='1')
    def test_unique_fallback(self):
        self.assertEqual(sync.match([self.row], self.api()), {'7': '0'})
        for get in (self.api(city='广州'), self.api(names=['张三丰']), self.api(mobile='elsewhere'),
                    self.api(names=['深圳张三', '张三'])):
            self.assertFalse(sync.match([self.row], get))
        self.assertEqual(sync.match([self.row], self.api('1', ['张三','张三'])), {'7':'1'})
        other = self.row.copy()
        other[0], other[3] = '8', '13900000000'
        self.assertFalse(sync.match([self.row, other], self.api()))

    def test_incomplete_page_and_wrong_owner(self):
        for user, key in [('a', 'b'), ('b', 'a')]:
            def get(path, body=None, **kwargs):
                if not body:
                    return {'external_userid':['a']}
                return {'external_contact_list': [{'external_contact': {'external_userid': key},
                          'follow_info': {'userid': user, 'createtime': 1600000000}}]}
            with self.assertRaises(ValueError):
                sync.contacts(get, 'a')

    def test_confirm_empty(self):
        def get(path, body=None, **kwargs):
            if not body:
                raise ValueError('externalcontact/list error 84061')
            return {'external_contact_list': []}
        self.assertEqual(sync.contacts(get, 'a'), {})

    @patch.dict(os.environ, WECOM_TEST_EMPLOYEE_CODE='T', WECOM_AGENT_ID='1')
    @patch.object(sync, 'contacts', return_value={})
    def test_only_designated_test_record_is_excluded(self, _):
        other = ['8', 'T', '测试打卡号', '', '8', '深圳市', 1]
        for code, name, skip in [('T', '测试打卡号', True), ('T', '张四', False), ('R', '测试打卡号', False)]:
            other[1:3] = code, name
            with patch.object(sync, 'staff', return_value=[self.row, other]), patch.object(
                    sync, 'match', wraps=sync.match) as matcher:
                result = sync.collect(self.api(), 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')
                self.assertEqual(result.get('excludedTestCode'), 'T' if skip else None)
                self.assertEqual(len(matcher.call_args.args[0]), 1 if skip else 2)

    def test_publication(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/'people.json'
            sync.publish({'ok': True}, path)
            with self.assertRaises(TypeError):
                sync.publish({'bad': set()}, path)
            self.assertEqual(path.read_text(), '{"ok":true}')
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)

    @patch.object(sync, 'contacts', return_value={})
    @patch.object(sync, 'match', return_value={'7':'AbC'})
    @patch.object(sync, 'staff', return_value=[row])
    def test_final_authorization_ignores_userid_case(self, *_):
        def get(path, **kwargs):
            return {'department/list': {'department':[{'id':2,'name':'销售中心'}]},
                    'user/list': {'userlist':[{'userid':'ABC','status':1}]},
                    'externalcontact/get_follow_user_list': {'follow_user':['abc']}}[path]
        self.assertEqual(len(sync.collect(get,'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')['sellers']), 1)


class Directory(unittest.TestCase):
    def test_handover_pagination(self):
        from wecom_directory import pending
        row = dict(handover_userid='a', external_userid='x', dimission_time=1700000000)
        def get(path, body):
            return ({'info':[row], 'next_cursor':'two', 'is_last':False} if not body['cursor'] else
                    {'info':[dict(row, handover_userid='b')], 'is_last':True})
        self.assertEqual(len(pending(get)), 2)
        self.assertEqual(pending(lambda *args: {'is_last':True}), [])
        with self.assertRaises(ValueError):
            pending(lambda *args: {'is_last':False, 'next_cursor':'missing'})
        with self.assertRaises(ValueError):
            pending(lambda path, body: {'info':[row], 'next_cursor':'two', 'is_last':False})


class VerifiedSales(unittest.TestCase):
    def setUp(self):
        from wecom_directory import verified_sales
        env = patch.dict(os.environ, WECOM_AGENT_ID='1', WECOM_CORP_ID='org')
        env.start()
        self.addCleanup(env.stop)
        self.verify = verified_sales
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name)/'verified-sales.json'
        self.api = PeopleTest().api(mobile='0')
        self.sales = [PeopleTest.row.copy()]
        self.old = self.verify('t', self.sales, self.api, self.path, 100)
        sync.publish(self.old, self.path)

    def limited(self, path, *args, **kwargs):
        if path == 'user/getuserid':
            raise ValueError('user/getuserid error 45009')
        return self.api(path, *args, **kwargs)

    def test_cache_is_bounded_and_refresh_failure_never_uses_stale_matches(self):
        self.assertNotIn(self.sales[0][3], self.path.read_text())
        self.assertEqual(self.verify('t', self.sales, self.limited, self.path, 43299), self.old)
        for now in (99,43300):
            with self.assertRaisesRegex(ValueError, '45009'):
                self.verify('t', self.sales, self.limited, self.path, now)
        self.assertEqual(self.verify('t', self.sales, self.api, self.path, 43301)['verified'],43301)

    def test_identity_scope_and_hr_changes_invalidate(self):
        for env in ({'WECOM_AGENT_ID':'2'}, {'WECOM_CORP_ID':'another'}):
            with patch.dict(os.environ, **env), self.assertRaisesRegex(ValueError, '45009'):
                self.verify('t', self.sales, self.limited, self.path, 101)
        with self.assertRaisesRegex(ValueError, '45009'):
            self.verify('other', self.sales, self.limited, self.path, 101)
        for idx, value in enumerate(['8','other','张四','13700000001','9','北京市',0]):
            sales = [self.sales[0].copy()]
            sales[0][idx] = value
            with self.assertRaises(ValueError):
                self.verify('t', sales, self.limited, self.path, 101)

    def test_authorization_checked_even_on_cache_hit(self):
        for endpoint, body in [('user/list', {'userlist':[dict(userid='0', name='深圳张三',
                                                               status=2, department=[3])]}),
                               ('externalcontact/get_follow_user_list', {'follow_user':['1']}),
                               ('agent/get', {'allow_partys':{'partyid':[3]}})]:
            def changed(path, *args, **kwargs):
                return body if path == endpoint else self.limited(path,*args,**kwargs)
            with self.assertRaises(ValueError):
                self.verify('t', self.sales, changed, self.path, 101)
