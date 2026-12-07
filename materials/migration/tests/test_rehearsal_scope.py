import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

from config import load
from migrate import check_websites


class RehearsalScopeTest(unittest.TestCase):
    def test_historical_selection_is_fixed_and_enables_requested_modules(self):
        cfg = load(Path(__file__).resolve().parents[1] / "arte-cloud-rehearsal.example.yaml")
        self.assertEqual(168, len(cfg["articles"]["selectionIds"]))
        self.assertIn(199, cfg["articles"]["selectionIds"])
        self.assertEqual([39], cfg["exclude"]["arte_base_tag_relation"])
        self.assertTrue(cfg["modules"]["websiteInfo"])
        self.assertFalse(cfg["modules"]["articleShares"])

    def test_empty_or_duplicate_article_list_is_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            cfg = folder / "scope.yaml"
            cfg.write_text('configVersion: 1\nsource:\n  sourceId: "test"\narticles:\n  selectionIdsFile: "ids.txt"\n')
            for data in ("", "1\n1\n"):
                (folder / "ids.txt").write_text(data)
                with self.assertRaisesRegex(ValueError, "unique IDs"):
                    load(cfg)

    def test_website_conflict_and_missing_row_block_without_exposing_content(self):
        planner = SimpleNamespace(issue=Mock())
        store = Mock()
        row = {"id": 1, "request_headers": "sensitive"}
        store.get.return_value = {"id": 1, "request_headers": "different"}
        store._compare.side_effect = ValueError("sensitive detail")
        self.assertEqual(0, check_websites(planner, store, [row]))
        self.assertNotIn("sensitive", str(planner.issue.call_args))
        planner.issue.reset_mock()
        store.get.return_value = None
        check_websites(planner, store, [row], require_present=True)
        self.assertIn("missing", planner.issue.call_args.args[2])


if __name__ == "__main__":
    unittest.main()
