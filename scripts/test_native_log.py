import unittest
from verify_native_log import EXPECTED, validate_native_log

RECORD = "[13Dec2026 16:58:17.600] [Server thread/INFO] "
SERVER = RECORD + "[net.minecraft.gametest.framework.GameTestServer/]: "
FIXTURE = RECORD + "[com.goodcontent.footprintsanddeathechoes.TraceGametestProbe/]: TRACES_NATIVE_TEST_PASS case="
SUMMARY = SERVER + "========= 13 GAME TESTS COMPLETE ======================\n" + SERVER + "All 13 required tests passed :)\n"


class NativeLogTest(unittest.TestCase):
    def test_requires_exact_case_inventory_and_forge_summary(self):
        rows = [FIXTURE + case + "\n" for case in sorted(EXPECTED)]
        validate_native_log("".join(rows) + SUMMARY)
        for text in ("".join(rows[:-1]) + SUMMARY, "".join(rows + [rows[0]]) + SUMMARY,
                     "".join(rows) + FIXTURE + "anotherFixture\n" + SUMMARY,
                     SUMMARY + "".join(rows), "".join(rows) + SUMMARY + SUMMARY,
                     "".join(rows) + "untrusted replay: " + SUMMARY.replace("\n", "\nuntrusted replay: "),
                     "".join(rows) + SUMMARY.replace("GameTestServer/", "FakeGameTestServer/"),
                     "".join(rows) + SUMMARY + "[main/ERROR] unrelated runtime error\n"):
            with self.subTest(text=text[-160:]), self.assertRaises(ValueError):
                validate_native_log(text)


if __name__ == "__main__":
    unittest.main()
