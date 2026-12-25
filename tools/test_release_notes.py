import unittest

from check_release_notes import validate, check_file, utf16_units


TAG = "v0.2.11"


def note(en, zh, en_detail="", zh_detail=""):
    return (f"### What's New in Bako {TAG}\n\n" + "\n".join(en)
            + "\n\n### Detailed changes\n" + en_detail
            + "\n\n<details>\n<summary>简体中文</summary>\n"
            + f"\n### Bako {TAG} 更新内容\n\n" + "\n".join(zh)
            + "\n\n### 详细更新内容\n" + zh_detail + "\n</details>\n")


class ReleaseNotesContractTest(unittest.TestCase):
    def test_actual_v0210(self):
        check_file("v0.2.10")

    def test_fewer_bullets_with_numbered_details(self):
        stats = validate(note(["- Fixed a crash"], ["- 修复崩溃"], "1. Details", "1. 详情"), TAG)
        self.assertEqual(stats["EN"][0], 1)
        self.assertEqual(stats["ZH"][0], 1)

    def test_six_bullets_with_additional_details(self):
        stats = validate(note(["- Fix " + str(i) for i in range(6)],
                              ["- 修复 " + str(i) for i in range(6)],
                              "- Additional detail", "- 补充细节"), TAG)
        self.assertEqual(stats["EN"][0], 6)
        self.assertEqual(stats["ZH"][0], 6)

    def test_seventh_summary_bullet_rejected(self):
        with self.assertRaisesRegex(ValueError, "summary bullets"):
            validate(note(["- Fix " + str(i) for i in range(7)], ["- 修复"]), TAG)

    def test_detail_bullet_leak_rejected(self):
        with self.assertRaisesRegex(ValueError, "detail bullets"):
            validate(note(["- Fix"], ["- 修复"], "- Detailed note"), TAG)

    def test_exact_utf16_boundary(self):
        body = note(["- " + "a" * 598], ["- 修复"])
        self.assertEqual(validate(body, TAG)["EN"][1], 600)

    def test_surrogate_pair_is_counted(self):
        self.assertEqual(utf16_units("😀"), 2)
        with self.assertRaisesRegex(ValueError, "exceeds 600"):
            validate(note(["- " + "😀" * 300], ["- 修复"]), TAG)

    def test_chinese_limit_and_missing_language(self):
        with self.assertRaisesRegex(ValueError, "ZH: .*exceeds 600"):
            validate(note(["- Fix"], ["- " + "修" * 599]), TAG)
        with self.assertRaisesRegex(ValueError, "Chinese notes"):
            validate("### What's New in Bako " + TAG + "\n- Fix", TAG)

    def test_invalid_summary_line(self):
        with self.assertRaisesRegex(ValueError, "unindented"):
            validate(note(["  - Fix"], ["- 修复"]), TAG)


if __name__ == "__main__":
    unittest.main()
