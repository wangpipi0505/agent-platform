import json
import unittest
from v07_um import call


class FixtureTest(unittest.TestCase):
    def chat(self, messages, names):
        result = call('http://127.0.0.1:28410', '/v1/chat/completions', body=dict(
            messages=messages, tools=[{'type':'function','function':{'name':n}} for n in names]))
        return result['choices'][0]['message']

    def test_directory_total_comes_from_structured_result(self):
        for total in (0, 37):
            result = dict(owner=dict(skillCode='um-list-approvals', padding='x'*250),
                          status='SUCCEEDED',structured=dict(code=200,total=total,rows=[]))
            msg = self.chat([dict(role='tool',content=json.dumps(result))],[])
            self.assertIn(f'待审批 {total} 条',msg['content'])
            self.assertNotIn('padding',msg['content'])

    def test_reject_requires_reason_and_available_tool(self):
        for text, tools in [('拒绝审批单 #19',['um-reject']),('批准审批单 #19',['um-reject'])]:
            self.assertFalse(self.chat([dict(role='user',content=text)],tools).get('tool_calls'))
        msg=self.chat([dict(role='user',content='拒绝审批单 #19，理由：材料不齐')],['um-reject'])
        self.assertEqual(json.loads(msg['tool_calls'][0]['function']['arguments']),
                         dict(approvalId=19,body=dict(approveOpinion='材料不齐')))

    def test_failed_directory_is_not_a_count(self):
        result=dict(owner=dict(skillCode='um-list-approvals'),status='FAILED',structured=dict(code=403,total=99))
        msg=self.chat([dict(role='tool',content=json.dumps(result))],[])
        self.assertNotIn('99',msg['content'])
        self.assertIn('未成功',msg['content'])


if __name__ == '__main__':
    unittest.main()
