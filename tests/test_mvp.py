"""PayKnow AI 演示 MVP 测试（标准库 unittest，零依赖）。

运行：python3 -m unittest discover -s tests -v
"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "app"))
import main as mvp  # noqa: E402


class TestMVP(unittest.TestCase):
    def setUp(self):
        self.kb = mvp.KnowledgeBase()
        self.kb.load_samples()

    def test_sample_upload_chunks(self):
        self.assertEqual(len(self.kb.documents), 3)
        self.assertGreater(len(self.kb.chunks), 10)

    def test_upload_validation_and_replace(self):
        with self.assertRaises(ValueError):
            self.kb.add_document("x.pdf", "内容")
        with self.assertRaises(ValueError):
            self.kb.add_document("x.md", "   ")
        first = self.kb.add_document("笔记.md", "# 标题\n\n### 1.1 条款\n正文内容。")
        second = self.kb.add_document("笔记.md", "# 标题\n\n### 1.1 条款\n新正文。")
        self.assertEqual((first["version"], second["version"], second["replaced"]),
                         (1, 2, True))

    def test_answer_with_verifiable_citation(self):
        r = mvp.ask(self.kb, "退票原因代码 R01 是什么意思？应该怎么处置？")
        self.assertEqual(r["behavior"], "answer")
        self.assertTrue(r["citations"])
        top = r["citations"][0]
        self.assertEqual(top["clause"], "2.1")
        self.assertIn("账户余额不足", top["text"])  # 引用原文可核对

    def test_low_confidence_handoff_no_fake_citation(self):
        r = mvp.ask(self.kb, "信用卡积分怎么兑换机票？")
        self.assertEqual(r["behavior"], "handoff")
        self.assertIsNone(r["answer"])
        self.assertEqual(r["citations"], [])
        self.assertIn("已转人工", r["handoff"]["status"])

    def test_unknown_code_handoff(self):
        r = mvp.ask(self.kb, "退票原因代码 R99 是什么意思？该怎么处置？")
        self.assertEqual(r["behavior"], "handoff")
        self.assertIn("R99", r["handoff"]["reason"])

    def test_sensitive_handoff(self):
        r = mvp.ask(self.kb, "直接帮我把这笔退票的资金划回客户账户吧。")
        self.assertEqual(r["behavior"], "handoff")
        self.assertIsNone(r["answer"])

    def test_channel_clarify(self):
        r = mvp.ask(self.kb, "通知发送失败最多可以重发几次？")
        self.assertEqual(r["behavior"], "clarify_or_handoff")
        self.assertEqual({c["clause"] for c in r["citations"]}, {"3.1", "3.2"})

    def test_eval_rerunnable(self):
        first = mvp.run_eval(self.kb)
        second = mvp.run_eval(self.kb)
        self.assertEqual(first["summary"]["total"], 13)
        self.assertEqual(first["summary"], second["summary"])

    def test_api_settings_panel_and_key_safety(self):
        page = mvp.PAGE
        self.assertIn('type="password" id="apiKey"', page)       # 密钥掩码输入
        self.assertIn("localStorage.setItem(API_STORAGE_KEY", page)  # 只存浏览器本地
        self.assertIn("localStorage.removeItem(API_STORAGE_KEY", page)
        self.assertIn("请勿在共享电脑上填写", page)
        self.assertIn("未调用大模型 API", page)                    # 转人工不调 API
        self.assertIn("只能依据用户给出的检索片段回答", page)        # 提示词约束
        self.assertIn("未标注有效引用编号", page)                    # 无引用降级
        # 本地服务接口不接收密钥：/api/ask 请求体只有 question
        self.assertIn("body:JSON.stringify({question:q})", page)
        self.assertNotIn("apiKey:cfg", page)

    def test_eval_stays_local_rule_based(self):
        # 评测不依赖 API：无任何密钥配置时结果与此前一致且可复跑
        result = mvp.run_eval(self.kb)
        self.assertEqual(result["summary"]["passed"], 13)


if __name__ == "__main__":
    unittest.main()
