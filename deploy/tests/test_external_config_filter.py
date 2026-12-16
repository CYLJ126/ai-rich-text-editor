import subprocess
import unittest
from pathlib import Path


FILTER = Path(__file__).resolve().parents[1] / "backend" / "filter-external-config.awk"
PROFILE_EXAMPLE = FILTER.parents[2] / "backend" / "profile" / "app.properties.example"


class ExternalConfigFilterTest(unittest.TestCase):
    def test_only_supported_external_settings_are_forwarded(self):
        values = """\
spring.r2dbc.url=r2dbc:mysql://example/test
elasticsearch.uris=http://example:9200
  arte.article.search.elasticsearch.namespace = stable
arte.ai-search.index.read-alias=conversation-stable-read
arte.ai-search.index.write-alias=conversation-stable-write
arte.ai-search.index.generation-prefix=conversation-stable-v2
arte.ai-search.sync.generation=conversation-stable-v2-g01
arte.observability.sql-log.enabled=true
arte.observability.sql-log.slow-threshold=100ms
arte.observability.sql-log.bind-value-sql=SELECT ?
# arte.ai-search.index.read-alias=ignored
arte.observability.sql-log.other=ignored
arte.ai-search.index.read-alias-extra=ignored
arte.ai-search.enabled=false
arte.article.search.elasticsearch.enabled=false
arte.ai-model-management.encryption-keys.primary=ignored
"""
        result = subprocess.run(["awk", "-f", str(FILTER)], input=values,
                                text=True, check=True, capture_output=True)
        self.assertEqual(result.stdout.splitlines(), values.splitlines()[:10])

    def test_article_chat_defaults_and_single_switch_are_forwarded(self):
        defaults = [line for line in PROFILE_EXAMPLE.read_text(encoding="utf-8").splitlines()
                    if line.startswith("arte.article.search.chat.")]
        self.assertEqual([line for line in defaults if line.split("=", 1)[0].endswith("enabled")],
                         ["arte.article.search.chat.enabled=true"])
        self.assertIn("arte.article.search.chat.top-k=10", defaults)
        self.assertIn("arte.article.search.chat.rerank=true", defaults)
        self.assertIn("arte.article.search.chat.contextual-bm25=true", defaults)
        key = "arte.article.search.chat.trial-keys=v1=test"
        obsolete = ["arte.article.search.chat." + name + "-enabled=false"
                    for name in ("trial", "auto", "version", "chapter-review")]
        result = subprocess.run(["awk", "-f", str(FILTER)], input="\n".join([*defaults, key, *obsolete]) + "\n",
                                text=True, check=True, capture_output=True)
        self.assertEqual(result.stdout.splitlines(), [*defaults, key])


if __name__ == "__main__":
    unittest.main()
