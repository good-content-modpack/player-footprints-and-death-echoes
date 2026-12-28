#!/usr/bin/env python3
"""Verify only this attempt's Forge completion records and the exact Footprints test inventory."""
from collections import Counter
from pathlib import Path
import re
import sys

EXPECTED = {
    "footTrafficProbeIsReadOnly", "persistenceSurvivesRestart", "waterErasesTraces",
    "loadedSupportLossPhysicallyErasesWithoutRenumbering", "rainExposureErodesOnlyUncoveredTrace",
    "annotationPersistsAfterTargetBlockReplaced", "globalTeamVisibleToSecondPlayer",
    "annotationOwnershipAndRevisionAreEnforced", "annotationEchoPersistsRevisesAndDeletesAtomically",
    "annotationEchoCapacityRejectsWithoutEviction", "deniedEchoEditLeavesNoteAndClipUnchanged",
    "operatorCanReplaceAnnotationEcho", "traceJourneyEventsAreCorrelatedAndPublishedOnce",
}
STAMP = r"(?:[0-9]{2}[A-Za-z]{3}[0-9]{4} )?[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{3})?"
RECORD = re.compile(rf"^\[{STAMP}\] \[Server thread/INFO\] \[([^\[\]]+)\]: (.+)$")
SUMMARY_LOGGERS = {"net.minecraft.gametest.framework.GameTestServer/", "minecraft/GameTestServer"}
CASE_LOGGER = "com.goodcontent.footprintsanddeathechoes.TraceGametestProbe/"


def validate_native_log(text):
    cases = Counter()
    complete = []
    passed = []
    errors = []
    for line in text.splitlines():
        if any(field in line for field in ("/ERROR]", "/FATAL]", "[ERROR]", "[FATAL]", "Mixin apply failed")):
            errors.append(line)
        record = RECORD.fullmatch(line)
        if not record:
            continue
        logger, message = record.groups()
        if logger == CASE_LOGGER:
            case = re.fullmatch(r"TRACES_NATIVE_TEST_PASS case=([a-zA-Z][a-zA-Z0-9]*)", message)
            if case:
                if complete or passed:
                    raise ValueError("named test evidence follows the terminal summary")
                cases[case[1]] += 1
        if logger in SUMMARY_LOGGERS:
            result = re.fullmatch(r"=+ ([0-9]+) GAME TESTS COMPLETE =+", message)
            success = re.fullmatch(r"All ([0-9]+) required tests passed :\)", message)
            if result:
                complete.append(int(result[1]))
            if success:
                passed.append(int(success[1]))
    if errors:
        raise ValueError(f"Native failed-operation diagnostics: {errors[:8]}")
    if complete != [len(EXPECTED)] or passed != [len(EXPECTED)]:
        raise ValueError(f"Invalid native completion: completed={complete}, passed={passed}")
    if cases != Counter(EXPECTED):
        missing = sorted(EXPECTED - cases.keys())
        extra = sorted(cases.keys() - EXPECTED)
        duplicates = sorted(name for name, count in cases.items() if count != 1)
        raise ValueError(f"Invalid native case inventory: missing={missing}, extra={extra}, repeated={duplicates}")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: verify_native_log.py <invocation latest.log>")
    try:
        validate_native_log(Path(sys.argv[1]).read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        sys.exit(str(error))
    print(f"Verified native completion for all {len(EXPECTED)} named cases")
