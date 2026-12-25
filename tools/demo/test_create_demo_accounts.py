"""Tests for create-demo-accounts.py: which targets it accepts and which password it uses (CI job "Infrastructure").

    python -m unittest discover -s tools/demo
"""
import importlib.util
import pathlib
import unittest

_spec = importlib.util.spec_from_file_location("demo", pathlib.Path(__file__).with_name("create-demo-accounts.py"))
demo = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(demo)


class TargetTest(unittest.TestCase):
    def test_local_stack_and_staging_are_accepted(self):
        self.assertTrue(demo.target_is_local("http://localhost:8180"))
        self.assertTrue(demo.target_is_local("http://127.0.0.1:3100/"))
        self.assertFalse(demo.target_is_local("https://staging.nela-app.de"))

    def test_everything_else_is_refused(self):
        for base in ("https://nela-app.de", "https://app.nela-app.de", "https://www.nela-app.de",
                     "https://nela.example.org", "https://nela-app.de/staging", "https://staging-nela-app.de", ""):
            with self.subTest(base=base), self.assertRaises(SystemExit):
                demo.target_is_local(base)


class PasswordTest(unittest.TestCase):
    def test_only_the_local_stack_has_a_default(self):
        self.assertEqual(demo.LOCAL_PASSWORD, demo.demo_password(True, None))
        with self.assertRaises(SystemExit):
            demo.demo_password(False, None)

    def test_a_given_password_is_used_and_must_be_long_enough(self):
        self.assertEqual("ein-langes-Passwort-1", demo.demo_password(False, "ein-langes-Passwort-1"))
        with self.assertRaises(SystemExit):
            demo.demo_password(False, "kurz")


if __name__ == "__main__":
    unittest.main()
