import os
import sys
from pathlib import Path
import unittest
from unittest.mock import Mock, patch

try:
    from PIL import Image
    import installed_smoke as smoke
    PILLOW = True
except ImportError:
    PILLOW = False


@unittest.skipUnless(sys.platform == 'linux', 'Installed Flatpak integration requires Linux')
@unittest.skipUnless(PILLOW, 'Installed Flatpak integration requires Pillow (python3-pil)')
class InstalledSmokeTest(unittest.TestCase):
    def test_failed_private_capture_never_falls_back_to_desktop_screenshot(self):
        with patch.dict(os.environ, DISPLAY=':9876'), \
             patch.object(Image.core, 'grabscreen_x11', side_effect=OSError('private display unavailable')), \
             patch('PIL.ImageGrab.shutil.which', return_value='/usr/bin/spectacle'), \
             patch('PIL.ImageGrab.subprocess.call') as fallback:
            with self.assertRaisesRegex(OSError, 'private display unavailable'):
                smoke.pixels((25, 195, 125))
            fallback.assert_not_called()

    def test_gateway_setup_failure_uninstalls_only_the_owned_commit(self):
        commands = []
        def run(*args):
            commands.append(args)
            return 'owned-commit'
        with patch.object(smoke, 'run', side_effect=run), \
             patch.object(smoke, 'server', side_effect=OSError('fixture bind failed')):
            with self.assertRaisesRegex(OSError, 'fixture bind failed'):
                smoke.main(Path('fixture.flatpak'))
        self.assertIn(('flatpak', 'uninstall', '--user', '--noninteractive', '-y', smoke.APP), commands)

    def test_process_cleanup_failure_still_closes_gateway_and_owned_installation(self):
        commands = []
        def run(*args):
            commands.append(args)
            if args[:2] == ('flatpak', 'ps'):
                raise OSError('process listing failed')
            return 'owned-commit'
        gateway = Mock()
        app = Mock(pid=12345)
        app.poll.return_value = None
        with patch.object(smoke.subprocess, 'Popen', return_value=app), \
             patch.object(smoke, 'run', side_effect=run), \
             patch.object(smoke, 'server', return_value=gateway), \
             patch.object(smoke, 'until', side_effect=RuntimeError('UI check failed')):
            with self.assertRaisesRegex(OSError, 'process listing failed') as failure:
                smoke.main(Path('fixture.flatpak'))
        self.assertIsInstance(failure.exception.__context__, RuntimeError)
        app.terminate.assert_called_once()
        app.wait.assert_called_once_with(timeout=15)
        gateway.shutdown.assert_called_once()
        gateway.server_close.assert_called_once()
        self.assertIn(('flatpak', 'uninstall', '--user', '--noninteractive', '-y', smoke.APP), commands)

    def test_changed_ref_is_preserved_when_cleanup_cannot_prove_ownership(self):
        def run(*args):
            if args[:2] == ('flatpak', 'uninstall'):
                self.fail('must preserve a ref that changed during the test')
            return 'other-commit'
        with patch.object(smoke, 'run', side_effect=run):
            with self.assertRaisesRegex(RuntimeError, 'ref changed'):
                smoke.uninstall('owned-commit')

    def test_existing_installation_is_never_replaced(self):
        commands = []
        def run(*args):
            commands.append(args)
            return smoke.APP
        with patch.object(smoke, 'run', side_effect=run):
            with self.assertRaisesRegex(RuntimeError, 'Refusing to replace'):
                smoke.main(Path('fixture.flatpak'))
        self.assertEqual(commands, [('flatpak', 'list', '--user', '--app', '--columns=application')])

    def test_ignored_resize_cannot_pass_using_existing_widget_pixels(self):
        app = Mock()
        app.poll.return_value = None
        with patch.object(smoke, 'run', return_value='WIDTH=1280\nHEIGHT=840'), \
             patch.object(smoke, 'pixels', return_value=[(430, 400)]), \
             patch.object(smoke.time, 'monotonic', side_effect=[0, 0, 31]), \
             patch.object(smoke.time, 'sleep'):
            with self.assertRaisesRegex(TimeoutError, 'window resize'):
                smoke.verify_resize('owned-window', app, [(430, 400)])

    def test_stale_pixels_after_resize_do_not_prove_a_fresh_widget_response(self):
        app = Mock()
        app.poll.return_value = None
        with patch.object(smoke, 'run', return_value='WIDTH=1200\nHEIGHT=800'), \
             patch.object(smoke, 'pixels', side_effect=lambda color: [(390, 360)] if color == smoke.BUTTON else None), \
             patch.object(smoke.time, 'monotonic', side_effect=[0, 0, 0, 0, 0, 0, 31]), \
             patch.object(smoke.time, 'sleep'):
            with self.assertRaisesRegex(TimeoutError, 'post-resize widget click'):
                smoke.verify_resize('owned-window', app, [(430, 400)])

    def test_page_reloaded_by_the_resize_cannot_pass_the_second_click(self):
        app = Mock()
        app.poll.return_value = None
        # Moved button, the loaded colour and the first click's colour again: what a reloaded page shows after one
        # more click. A check for the loaded colour alone would pass here.
        shown = {smoke.BUTTON: [(390, 360)], smoke.LOADED: [(0, 0)] * 2000, smoke.CLICKED: [(0, 0)] * 2000}
        with patch.object(smoke, 'run', return_value='WIDTH=1200\nHEIGHT=800'), \
             patch.object(smoke, 'pixels', side_effect=shown.get), \
             patch.object(smoke.time, 'monotonic', side_effect=[0, 0, 0, 0, 0, 0, 31]), \
             patch.object(smoke.time, 'sleep'):
            with self.assertRaisesRegex(TimeoutError, 'post-resize widget click'):
                smoke.verify_resize('owned-window', app, [(430, 400)])

    def test_an_app_that_ignores_terminate_is_killed(self):
        app = Mock(pid=12345)
        app.poll.return_value = None
        app.wait.side_effect = [smoke.subprocess.TimeoutExpired('kyllene', 15), 0]
        with patch.object(smoke, 'run', return_value=''):
            smoke.stop(app)
        app.terminate.assert_called_once()
        app.kill.assert_called_once()

    def test_post_install_lookup_failure_reports_retained_or_unknown_state_without_deletion(self):
        for reconciliation_fails in (False, True):
            commands = []
            def run(*args):
                commands.append(args)
                if args[:2] == ('flatpak', 'info'):
                    raise OSError('commit lookup failed')
                if args[:2] == ('flatpak', 'list') and len(commands) > 1:
                    if reconciliation_fails:
                        raise OSError('reconciliation unavailable')
                    return smoke.APP
                return ''
            with self.subTest(reconciliation_fails=reconciliation_fails), patch.object(smoke, 'run', side_effect=run):
                with self.assertRaisesRegex(RuntimeError, 'commit unknown'):
                    smoke.main(Path('fixture.flatpak'))
            self.assertEqual(sum(c[:2] == ('flatpak', 'list') for c in commands), 2)
            self.assertFalse(any(c[:2] == ('flatpak', 'uninstall') for c in commands))

    def test_stale_layout_is_not_used_for_the_post_resize_click(self):
        app = Mock()
        app.poll.return_value = None
        with patch.object(smoke, 'run', return_value='WIDTH=1200\nHEIGHT=800') as commands, \
             patch.object(smoke, 'pixels', return_value=[(430, 400)]), \
             patch.object(smoke.time, 'monotonic', side_effect=[0, 0, 0, 0, 31]), \
             patch.object(smoke.time, 'sleep'):
            with self.assertRaisesRegex(TimeoutError, 'resized widget layout'):
                smoke.verify_resize('owned-window', app, [(430, 400)])
        self.assertFalse(any('mousemove' in call.args for call in commands.call_args_list))

    def test_repo_install_uses_disposable_remote_and_removes_it_after_uninstall(self):
        commands = []
        def run(*args):
            commands.append(args)
            if args[:2] == ('flatpak', 'remotes'):
                return ''
            return 'owned-commit'
        with patch.object(smoke, 'run', side_effect=run), \
             patch.object(smoke, 'server', side_effect=OSError('fixture bind failed')):
            with self.assertRaisesRegex(OSError, 'fixture bind failed'):
                smoke.main(Path('flatpak-repo'), from_repo=True, branch='devel')
        remote = f'kyllene-smoke-{os.getpid()}'
        self.assertIn(('flatpak', 'build-update-repo', 'flatpak-repo'), commands)
        self.assertIn(('flatpak', 'remote-add', '--user', '--no-gpg-verify', remote, Path('flatpak-repo').resolve().as_uri()), commands)
        self.assertIn(('flatpak', 'install', '--user', '--noninteractive', '-y', remote, f'{smoke.APP}//devel'), commands)
        uninstall_idx = commands.index(('flatpak', 'uninstall', '--user', '--noninteractive', '-y', smoke.APP))
        delete_idx = commands.index(('flatpak', 'remote-delete', '--user', '--force', remote))
        self.assertLess(uninstall_idx, delete_idx)

    def test_repo_install_refuses_to_overwrite_existing_remote(self):
        remote = f'kyllene-smoke-{os.getpid()}'
        commands = []
        def run(*args):
            commands.append(args)
            if args[:2] == ('flatpak', 'remotes'):
                return remote
            return ''
        with patch.object(smoke, 'run', side_effect=run):
            with self.assertRaisesRegex(RuntimeError, 'existing remote'):
                smoke.main(Path('flatpak-repo'), from_repo=True, branch='devel')
        self.assertFalse(any(c[:2] == ('flatpak', 'remote-add') for c in commands))

    def test_connect_and_sign_in_uses_keyboard_instead_of_fixed_button_points(self):
        actions = []
        service = Mock(server_port=41234, calls=[], served=[], authenticated=False)

        def click(x, y):
            actions.append(('click', x, y))

        def xdo(*args):
            actions.append(('xdo', *args))
            if args == ('key', 'Return'):
                if ('GET', '/api/status') not in service.served:
                    service.calls.append(('GET', '/api/status'))
                    service.served.append(('GET', '/api/status'))
                elif service.served.count(('GET', '/api/status')) == 1:
                    service.calls.append(('GET', '/api/status'))
                    service.served.append(('GET', '/api/status'))
                else:
                    service.authenticated = True

        def attempt(step, done, description, tries=3):
            for _ in range(tries):
                step()
                if done():
                    return True
            raise TimeoutError(description)

        with patch.object(smoke.time, 'sleep'):
            smoke.connect_and_sign_in(service, attempt, click, xdo)

        self.assertTrue(service.authenticated)
        self.assertEqual(service.served.count(('GET', '/api/status')), 2)
        clicks = [(a[1], a[2]) for a in actions if a[0] == 'click']
        # Never click fixed button points below the address field (such as Continue or Sign in):
        # extra help rows on ConnectScreen (like Behind Pangolin?) shift those buttons downward.
        self.assertTrue(all(y <= 300 for _, y in clicks), f'unexpected clicks: {clicks}')
        self.assertIn(('xdo', 'type', '--clearmodifiers', 'http://127.0.0.1:41234'), actions)
        self.assertEqual(actions.count(('xdo', 'key', 'Return')), 3)
