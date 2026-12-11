"""对照编译产物导出的 Spring 映射，验证本机发布范围和审批边界。"""
import json
import unittest
from v08_contracts import OPS, OUT, contract


class Contracts(unittest.TestCase):
    def test_controller_and_request_binding(self):
        mappings = json.loads((OUT/'runtime/mappings.json').read_text(encoding='utf-8-sig'))
        for key in OPS:
            with self.subTest(key=key):
                c = contract(key)
                route = c['httpMethod']+' /'+c['endpoint'].split('/',3)[3]
                handler = mappings[route]
                m = c['httpMapping']
                props = c['inputSchema']['properties']
                if m['body']:
                    fields = props[m['body']]['properties']
                    self.assertFalse(set(fields)-set(handler['bodyFields']))
                for source in ('path','query'):
                    for name in m[source]:
                        if key=='submit' and name=='intent':
                            continue  # 平台审批元数据，业务请求体不含此字段。
                        self.assertIn(source+' '+name,handler['parameters'])

    def test_only_submission_writes(self):
        for key in OPS:
            c = contract(key)
            self.assertEqual(c['guard']['roles'],['SGV_DEMO'])
            e = c['execution']
            self.assertEqual(e['readonly'],key!='submit')
            self.assertEqual(e['sideEffect'],key=='submit')
        e = contract('submit')['execution']
        self.assertEqual(e['confirmRoles'],['ADMIN'])
        self.assertFalse(e['idempotent'])
        self.assertEqual(e['approval'],dict(mode='SINGLE_STEP',businessIntentInput='intent'))

    def test_long_id_and_joint_constraint(self):
        self.assertEqual(contract('detail')['inputSchema']['properties']['id']['type'],'string')
        body = contract('joint')['inputSchema']['properties']['body']
        self.assertIn('observationConstraints',body['required'])
        self.assertNotEqual(contract('joint')['endpoint'],contract('observe')['endpoint'])


if __name__=='__main__':
    unittest.main()
