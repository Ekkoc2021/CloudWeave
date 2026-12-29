"""Offline protocol checks. No preview identity or provider key needed."""
import json
import secrets
import threading
import unittest
import urllib.error
import urllib.request

from telecom_ticket_mcp import TICKETS, server


class TicketProtocolTest(unittest.TestCase):
    def setUp(self):
        self.token = secrets.token_urlsafe(32)
        self.srv = server(self.token, 0)
        self.addCleanup(self.srv.server_close)
        threading.Thread(target=self.srv.serve_forever, args=(0.02,), daemon=True).start()
        self.addCleanup(self.srv.shutdown)

    def rpc(self, method, token=None, **params):
        req = urllib.request.Request(
            'http://127.0.0.1:%d/mcp' % self.srv.server_port,
            data=json.dumps(dict(jsonrpc='2.0', method=method, id=7, params=params)).encode(),
            headers={'Authorization': 'Bearer ' + (token or self.token)})
        with urllib.request.urlopen(req, timeout=3) as r:
            return json.load(r)

    def test_requires_service_credential(self):
        with self.assertRaises(urllib.error.HTTPError) as err:
            self.rpc('tools/list', 'incorrect')
        self.assertEqual(401, err.exception.code)
        self.assertEqual(0, self.srv.calls)

    def test_forbids_writes_unknown_methods_and_extra_parameters(self):
        known = dict(workOrderId=next(iter(TICKETS)))
        self.assertIn('error', self.rpc('tools/call', name='close_ticket', arguments=known))
        self.assertIn('error', self.rpc('tools/call', name='lookup_ticket', arguments=dict(known, write=True)))
        self.assertIn('error', self.rpc('tools/write'))
        self.assertEqual(0, self.srv.calls)

    def test_single_read_only_tool_and_three_distinct_cases(self):
        tool, = self.rpc('tools/list')['result']['tools']
        self.assertTrue(tool['annotations']['readOnlyHint'])
        for key, progress in TICKETS.items():
            reply = self.rpc('tools/call', name=tool['name'], arguments=dict(workOrderId=key))
            text = reply['result']['content'][0]['text']
            self.assertIn(key, text)
            self.assertIn(progress, text)
        self.assertEqual(3, self.srv.calls)

    def test_no_synthetic_match_never_echoes_arbitrary_input(self):
        reply = self.rpc('tools/call', name='lookup_ticket', arguments=dict(workOrderId='UNRECOGNIZED'))
        text = reply['result']['content'][0]['text']
        self.assertIn('未找到', text)
        self.assertNotIn('UNRECOGNIZED', text)


if __name__ == '__main__':
    unittest.main()
