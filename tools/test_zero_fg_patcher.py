import unittest

from patch_zero_fg import replace_once


class ReplaceOnceTests(unittest.TestCase):
    def test_replaces_exactly_one_match(self):
        self.assertEqual(
            replace_once("before", "before", "after", "fixture.cpp", "test"),
            "after",
        )

    def test_is_idempotent(self):
        self.assertEqual(
            replace_once("after", "before", "after", "fixture.cpp", "test"),
            "after",
        )

    def test_rejects_missing_source(self):
        with self.assertRaises(RuntimeError):
            replace_once("unrelated", "before", "after", "fixture.cpp", "test")

    def test_rejects_ambiguous_source(self):
        with self.assertRaises(RuntimeError):
            replace_once("before before", "before", "after", "fixture.cpp", "test")


if __name__ == "__main__":
    unittest.main()
