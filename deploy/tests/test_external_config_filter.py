import subprocess
import unittest
from pathlib import Path


FILTER = Path(__file__).resolve().parents[1] / "backend" / "filter-external-config.awk"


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


if __name__ == "__main__":
    unittest.main()
