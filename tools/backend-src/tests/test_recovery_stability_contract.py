import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]


class RecoveryStabilityContractTest(unittest.TestCase):
    def test_cancelled_live_resolution_does_not_publish_failure_or_retry(self):
        text = (ROOT / 'android/app/src/main/java/com/qiubo/optimaltv/ui/player/PlayerViewModel.kt').read_text(encoding='utf-8')
        start = text.index('private suspend fun bootLive(fresh: Boolean)')
        end = text.index('\n    private ', start + 1)
        body = text[start:end]
        self.assertNotIn('runCatching { Graph.live.liveStreamSources', body)
        # 快速扫描与完整补搜都必须原样抛出取消；完整补搜结束后还要再检查一次，
        # 然后才能进入最终的「无信号」分支并安排自动重试。
        self.assertEqual(2, body.count('throw cancelled'))
        self.assertLess(body.index('throw cancelled'), body.index('sources.isEmpty()'))
        self.assertLess(
            body.index('currentCoroutineContext().ensureActive()'),
            body.rindex('sources.isEmpty()'),
        )
        self.assertLess(
            body.rindex('sources.isEmpty()'),
            body.index('scheduleLiveAutoRetry()'),
        )

if __name__ == '__main__':
    unittest.main()
