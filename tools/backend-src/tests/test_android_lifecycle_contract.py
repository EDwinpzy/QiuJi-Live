import pathlib
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[3]
APPS = (ROOT / "android" / "app",)


class AndroidLifecycleContractTest(unittest.TestCase):
    def test_tv_uses_non_sticky_backend_and_explicit_exit(self):
        for app in APPS:
            main = app / "src" / "main" / "java" / "com" / "qiubo" / "optimaltv"
            backend = (main / "BackendService.kt").read_text(encoding="utf-8")
            activity = (main / "MainActivity.kt").read_text(encoding="utf-8")
            exit_coordinator = (main / "lifecycle" / "ExitCoordinator.kt").read_text(encoding="utf-8")
            self.assertIn("ACTION_SHUTDOWN", backend)
            self.assertIn("return START_NOT_STICKY", backend)
            self.assertNotIn("return START_STICKY", backend)
            self.assertIn("BIND_AUTO_CREATE", backend)
            self.assertIn("onServiceDisconnected", backend)
            self.assertIn("rebind()", backend)
            self.assertIn("BackendService.unbind()", exit_coordinator)
            self.assertIn("ExitCoordinator.exit(this)", activity)
            self.assertIn("finishAndRemoveTask()", exit_coordinator)
            self.assertIn("killProcess", exit_coordinator)

    def test_tv_signals_foreground_network_refresh(self):
        for app in APPS:
            main = app / "src" / "main" / "java" / "com" / "qiubo" / "optimaltv"
            application = (main / "App.kt").read_text(encoding="utf-8")
            activity = (main / "MainActivity.kt").read_text(encoding="utf-8")
            live = (main / "ui" / "live" / "LiveScreen.kt").read_text(encoding="utf-8")
            self.assertIn("AppLifecycleManager.init", application)
            self.assertIn("AppLifecycleManager.onForeground", activity)
            self.assertIn("AppLifecycleManager.onBackground", activity)
            self.assertIn("refreshEpoch", live)

    def test_tv_retries_backend_when_activity_returns_foreground(self):
        for app in APPS:
            main = app / "src" / "main" / "java" / "com" / "qiubo" / "optimaltv"
            activity = (main / "MainActivity.kt").read_text(encoding="utf-8")
            resume = activity[activity.index("override fun onResume()"):activity.index("override fun onPause()")]
            self.assertIn("BackendService.ensure(this)", resume)

    def test_tv_player_renews_live_after_long_background(self):
        for app in APPS:
            player = app / "src" / "main" / "java" / "com" / "qiubo" / "optimaltv" / "ui" / "player" / "PlayerViewModel.kt"
            source = player.read_text(encoding="utf-8")
            self.assertIn("hostPausedAtMs", source)
            self.assertIn("AppLifecyclePolicy.onForeground", source)
            self.assertIn("REFRESH_AND_RENEW_LIVE", source)

    def test_tv_source_lookup_waits_for_and_restarts_embedded_backend(self):
        for app in APPS:
            repository = (
                app / "src" / "main" / "java" / "com" / "qiubo" / "optimaltv"
                / "data" / "repo" / "LiveRepository.kt"
            )
            source = repository.read_text(encoding="utf-8")
            lookup = source[source.index("private suspend fun getLiveSource"):source.index("private suspend fun getMatches")]
            self.assertIn("waitBackendReady(base)", lookup)
            self.assertIn("BackendService.ensure(appContext)", source)

    def test_live_back_handler_hands_the_top_level_back_key_to_activity(self):
        for app in APPS:
            live = (
                app / "src" / "main" / "java" / "com" / "qiubo" / "optimaltv"
                / "ui" / "live" / "LiveScreen.kt"
            ).read_text(encoding="utf-8")
            self.assertIn(
                "HomeBackState.update(atTop && (heroes.isEmpty() || heroFocused))",
                live,
            )
            self.assertIn("LiveBackHandler(backEnabled = backEnabled)", live)
            self.assertIn("BackHandler(enabled = backEnabled.value, onBack = onBack)", live)


if __name__ == "__main__":
    unittest.main()
