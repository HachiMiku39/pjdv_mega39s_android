import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools/benchmark"))
import bench as b

LAYER = "SurfaceView[org.pjdv.android.bench/org.pjdv.android.EdenTestActivity](BLAST)#812"
START = 817234560001
BASELINE = [b.LEFT + round(n*b.NS/60) for n in range(190*60)]


def surface(times):
    return "16666667\n" + "\n".join("1 %d 3" % n for n in times)


class Timing(unittest.TestCase):
    def test_exact_window_actual_column_duplicates_pending(self):
        h = b.History(START)
        h.feed(surface([0,b.LIMIT,START+b.LEFT-1,START+b.LEFT,START+b.LEFT+2,START+b.LEFT]))
        h.feed(surface([START+b.LEFT,START+b.RIGHT,START+b.RIGHT-1,START+b.RIGHT+1]))
        self.assertEqual(h.frames, {b.LEFT,b.LEFT+2,b.RIGHT-1})
        self.assertFalse(h.problems)

    def test_invalid_history(self):
        for line in ["", "permission denied", "0\n12 3 45"]:
            with self.assertRaises(ValueError):
                b.latency(line)

    def test_gaps_do_not_invent_jank(self):
        h = b.History(0)
        h.feed(surface(BASELINE[:122]))
        h.feed(surface(BASELINE[-122:]))
        self.assertIn("history-gap",h.problems)
        result = b.stats(sorted(h.frames),h.problems)
        self.assertNotIn("fps", result)
        self.assertNotIn("over50",result)

    def test_percentile_and_strict_boundary(self):
        self.assertEqual(b.percentile(list(range(1,101)),95),95)
        self.assertEqual(b.percentile(list(range(1,101)),99),99)
        tr = BASELINE[:]
        tr[1] = b.LEFT+50_000_000
        tr[2] = tr[1]+50_000_001
        x = b.stats([tr[0],tr[1],tr[2]]+tr[7:],[])
        self.assertEqual(x["over50"],1)
        self.assertAlmostEqual(x["maximum"],50.000001)

    def test_fps_denominator(self):
        s = b.stats(BASELINE,[])
        self.assertAlmostEqual(s["fps"],60,places=6)
        self.assertAlmostEqual(s["p99"],16.666667)
        self.assertEqual(s["over50"],0)
        self.assertEqual(s["frames"],11400)

    def test_missing_head_or_tail(self):
        for times in [[],[b.LEFT],BASELINE[30:],BASELINE[:-31]]:
            self.assertIn("incomplete-window", b.stats(times,[])["problems"])

    def test_app_missing_timing_keeps_sensors(self):
        r = dict(b.synthetic(0), times_ns=[],source="vulkan",synthetic=False,
                 problems=["no-complete-vulkan-history"])
        summary=b.summarize(r)
        self.assertEqual(summary["battery_c"]["count"],190)
        self.assertNotIn("fps",summary)
        self.assertTrue(all(row[1] is None for row in summary["series"]))

    def test_recommendations(self):
        for rate, height, expected in [
            (60,1080,(1080,60,True)),(60,720,(720,60,True)),
            (55,1080,(720,60,False)),(55,720,(0,60,False)),
            (40,1080,(720,30,False)),(29,720,(0,30,False))]:
            times = [b.LEFT + round(n*b.NS/rate) for n in range(190*rate)]
            pick = b.assess(times, b.stats(times,[]),height)["suggestion"]
            self.assertEqual((pick["height"],pick["fps"],pick["verified"]),expected)
        ninety = [b.LEFT + round((i//2*3+i%2)*b.NS/90) for i in range(11400)]
        self.assertTrue(b.assess(ninety,b.stats(ninety,[]),720)["suggestion"]["verified"])

    def test_reject_invalid_samples_and_stale_suggestions(self):
        for times in [[], BASELINE[30:], BASELINE[:300]+BASELINE[441:],
                      [b.LEFT+round(i*b.NS/90) for i in range(190*90)]]:
            self.assertIsNone(b.assess(times,b.stats(times,[]),720))
        raw = dict(b.synthetic(0), times_ns=[], assessment={"suggestion":{"verified":True}})
        self.assertIsNone(b.summarize(raw)["assessment"])

    def test_short_stalls_and_long_frames(self):
        slow = [t for i,t in enumerate(BASELINE) if i < 11250 or i%2 == 0]
        jank = [t for i,t in enumerate(BASELINE) if not (1000 <= i <= 10003 and 1<=i%1000<=3)]
        for times in (slow,jank):
            detail = b.stats(times,[])
            self.assertGreater(detail["fps"],59)
            self.assertFalse(b.assess(times,detail,720)["suggestion"]["verified"])
        self.assertEqual(b.assess(slow,b.stats(slow,[]),720)["worst_5s"],45)
        self.assertEqual(b.stats(jank,[])["over50"],10)

    def test_missing_temperature_is_not_zero(self):
        r = b.synthetic(1)
        r["telemetry"] = [{"s":30, "rss_mib":1024, "battery_c":None}]
        s=b.summarize(r)
        self.assertEqual(s["battery_c"],{})
        self.assertEqual(s["rss_mib"]["mean"],1024)
        self.assertIsNone(s["series"][0][4])

    def test_no_mixing(self):
        for edit in ({"mode":"PV"},{"difficulty":"HARD"},{"autoplay":False},{"mods":True},
                     {"window_s":[24,215]},{"outfit":"custom"},{"target_fps":30},
                     {"surface_px":[1280,720]}, {"synthetic":False},{"filter":"bilinear"}):
            with self.subTest(edit=edit),self.assertRaises(ValueError):
                b.clean_run(dict(b.synthetic(0),**edit))
        for label,panel,height in [("fold7","inner",720),("fold7","cover",1080),("xiaomi15u","cover",720)]:
            with self.assertRaises(ValueError):
                b.device_match(b.synthetic(1),label,panel,height)

    def test_allowlisted_report_and_html(self):
        with tempfile.TemporaryDirectory() as folder:
            p=Path(folder)/"out.html"
            r=dict(b.synthetic(1), serial="secret-value", model="SM-F966</script><script>test()")
            r["telemetry"][0]["path"]="secret-value"
            b.report([r,b.synthetic(2,1080)],p)
            text=p.read_text(encoding="utf8")
            self.assertNotIn("secret-value",text)
            self.assertNotIn("</script><script>test()",text)
            self.assertNotIn("/*RUN_DATA*/",text)
            self.assertIn("合成数据",text)
            self.assertNotIn("https://",text)


class TestADB(unittest.TestCase):
    def test_layer_identity(self):
        listing="\n".join([LAYER, "RequestedLayerState{"+LAYER+" parent=10}",
                           "Background for "+LAYER,LAYER.replace("Test","Game"),
                           LAYER.replace("android.bench","android"), LAYER+"bad"])
        self.assertEqual(b.layers(listing),{LAYER})
        old="SurfaceView[org.pjdv.android/.EdenTestActivity](BLAST)#93"
        self.assertEqual(b.layers(old,b.PACKAGES[1]),{old})
        xiaomi="ba264b0 SurfaceView[org.pjdv.android/org.pjdv.android.EdenTestActivity](BLAST)#25222"
        listing="RequestedLayerState{"+xiaomi+" parentId=25221}"
        self.assertEqual(b.layers(listing,b.PACKAGES[1]),{xiaomi})
        self.assertFalse(b.layers("Background for "+xiaomi,b.PACKAGES[1]))

    def test_reject_changed_or_aborted_marker(self):
        meta=dict(b.synthetic(1), pid=900, start_ns=START, state="running")
        for delta in (dict(pid=902),dict(start_ns=START+1),dict(state="aborted")):
            with self.subTest(change=delta):
                adb=b.ADB("adb","fake")
                with patch.object(adb,"marker",side_effect=[meta,dict(meta,**delta)]), \
                        patch.object(adb,"shell",return_value="900"):
                    with self.assertRaises(ValueError):
                        b.capture(adb,"fold7","cover",720,30)

    def test_reject_mislabelled_fold(self):
        with self.assertRaises(ValueError):
            b.summarize(dict(b.synthetic(2),display_px=[2520,1080]))

    def test_only_read_commands(self):
        adb=b.ADB("adb","device")
        with patch.object(b.subprocess,"run") as launch:
            for command in [("input","tap","1","2"),("dumpsys","SurfaceFlinger","--latency-clear"),
                            ("settings","put","system","a","0"),("cat","arbitrary"),("logcat",),
                            ("dumpsys","SurfaceFlinger","--latency",LAYER+";id")]:
                with self.assertRaises(ValueError):
                    adb.shell(*command)
            launch.assert_not_called()
            launch.return_value.returncode=0
            adb.shell("dumpsys","SurfaceFlinger","--latency",LAYER)
            self.assertEqual(launch.call_args.args[0][:4],["adb","-s","device","shell"])
            self.assertEqual(b.shlex.split(launch.call_args.args[0][4])[-1],LAYER)

    def test_full_replay_without_hardware(self):
        end=dict(b.synthetic(2),source="vulkan",synthetic=False,times_ns=[],
                 problems=["no-complete-vulkan-history"])
        class Replay:
            package=b.PACKAGES[0]
            base="fixture/"
            now=0
            def marker(self):
                return dict(end, state="running" if self.now<215 else "done", start_ns=START, pid=33)
            def shell(self, *args):
                if args[0]=="pidof": return "33"
                if args[-1]=="--list": return "RequestedLayerState{"+LAYER+"}"
                if args[0]=="cat": return json.dumps(end)
                assert args[-1]==LAYER
                n=round(self.now*60)
                return surface([START+round(i*b.NS/60) for i in range(n-126,n+1)])
            def advance(self,duration):
                self.now+=duration
        fake=Replay()
        with patch.object(b.time,"monotonic",lambda:fake.now),patch.object(b.time,"sleep",fake.advance):
            out=b.capture(fake,"fold7","inner",720,30)
        self.assertEqual(out["times_ns"],BASELINE)
        self.assertEqual(out["problems"],[])
        self.assertEqual(out["source"],"surfaceflinger")
        self.assertNotIn("pid",out)
        self.assertNotIn("start_ns",out)
        self.assertEqual(out["telemetry"],end["telemetry"])


class HighRefresh(unittest.TestCase):
    def make(self, rate):
        return [b.LEFT + round(i * b.NS / rate) for i in range(190 * rate)]

    def test_baseline_still_rejects_high_refresh(self):
        for rate in (90, 120):
            ts = self.make(rate)
            detail = b.stats(ts, [])
            self.assertIsNone(b.assess(ts, detail, 720))

    def test_high_refresh_vectors(self):
        ts120 = self.make(120)
        d120 = b.stats(ts120, [])
        ok = b.assess_high_refresh(ts120, d120, 720, dict(
            display_mode_hz=120, requested_hz=120, notes_target_hz=120,
            main_frames=11400, extra_note_frames=11400))
        self.assertTrue(ok["main_passes_60"])
        self.assertTrue(ok["high_refresh_ready"])
        self.assertIsNone(ok["fallback_reason"])

        fake = b.assess_high_refresh(ts120, d120, 720, dict(
            display_mode_hz=120, requested_hz=120, notes_target_hz=120,
            main_frames=11400, extra_note_frames=0))
        self.assertFalse(fake["high_refresh_ready"])
        self.assertEqual(fake["fallback_reason"], "no-independent-note-frames")

        ts60 = self.make(60)
        d60 = b.stats(ts60, [])
        cap60 = b.assess_high_refresh(ts60, d60, 720, dict(
            display_mode_hz=120, requested_hz=120, notes_target_hz=120,
            main_frames=11400, extra_note_frames=0))
        self.assertTrue(cap60["main_passes_60"])
        self.assertFalse(cap60["high_refresh_ready"])
        self.assertEqual(cap60["fallback_reason"], "panel-high-hz-output-60")

        ts90 = self.make(90)
        d90 = b.stats(ts90, [])
        cap90 = b.assess_high_refresh(ts90, d90, 720, dict(
            display_mode_hz=90, requested_hz=120, notes_target_hz=120,
            main_frames=11400, extra_note_frames=5700))
        self.assertFalse(cap90["high_refresh_ready"])
        self.assertEqual(cap90["fallback_reason"], "panel-90hz-cap")

        sw = b.assess_high_refresh(ts120, d120, 720, dict(
            display_mode_hz=120, requested_hz=120, notes_target_hz=120,
            main_frames=11400, extra_note_frames=11400, swapchain_changed=True))
        self.assertFalse(sw["high_refresh_ready"])
        self.assertEqual(sw["fallback_reason"], "swapchain-or-panel-changed")

        self.assertIsNone(b.assess_high_refresh([], b.stats([], []), 720, dict(
            display_mode_hz=120, requested_hz=120, notes_target_hz=120)))

    def test_diagnostics_allowlist(self):
        raw = dict(b.synthetic(2), diagnostics=dict(
            requested_hz=60, display_mode_hz=120.0, start_display_mode_hz=120.0,
            main_frames=11400, extra_note_frames=0, dropped_meta_count=0,
            swapchain_changed=False, timing_ext=True, timing_failed=False,
            unexpected_secret="/secret/path"))
        cleaned = b.clean_run(raw)
        self.assertEqual(cleaned["diagnostics"]["display_mode_hz"], 120.0)
        self.assertEqual(cleaned["diagnostics"]["main_frames"], 11400)
        self.assertNotIn("unexpected_secret", cleaned["diagnostics"])
        bad = dict(b.synthetic(2), diagnostics=dict(display_mode_hz=float("nan")))
        with self.assertRaises(ValueError):
            b.clean_run(bad)


if __name__=="__main__":
    unittest.main()
