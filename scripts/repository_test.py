#!/usr/bin/env python3
"""Exercise the Git content checks on in-memory blobs. No history is rewritten."""
import hashlib
import unittest

from check_repository import check_content


class RepositoryTest(unittest.TestCase):
    def test_exact_upstream_copy_with_unrecognized_name(self):
        # The path is allowed and the contents are text. The upstream digest must disqualify it.
        sample = b"fixture with upstream text\n"
        paths = {"abc": {"docs/appendix.md"}}
        corpus = {hashlib.sha256(sample).digest()}
        failures = []
        check_content("abc", sample, paths, failures, corpus)
        self.assertTrue(failures)
        failures.clear()
        check_content("abc", b"Original design notes\n", paths, failures, corpus)
        self.assertFalse(failures)

    def test_only_the_reviewed_wrapper_can_be_binary(self):
        for path, data in [("scripts/test.py", b"PK\x03\x04body"),
                           ("gradle/wrapper/gradle-wrapper.jar", b"other binary"),
                           ("kernel/src/main/java/Move.java", b"package com.sun.electric.other;")]:
            failures = []
            check_content("abc", data, {"abc": {path}}, failures)
            self.assertTrue(failures, path)


if __name__ == "__main__":
    unittest.main()
