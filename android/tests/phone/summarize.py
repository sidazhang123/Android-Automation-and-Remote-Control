"""离线核验真机图检 JSONL，只处理测试数值，不读取图片或设备标识。"""
from pathlib import Path
import json
import math
import statistics
import os
from collections import Counter

HERE = Path(__file__).resolve().parent
MODES = ("same", "edit", "move", "moveEdit", "tint", "tintEdit", "size", "sizeEdit")


def latency(times):
    """输入微秒，输出毫秒中位数和最近秩法 P95，首帧由调用方单列。"""
    values = sorted(times)
    return dict(n=len(values), p50_ms=round(statistics.median(values)/1000, 3),
                p95_ms=round(values[math.ceil(0.95*len(values))-1]/1000, 3),
                max_ms=round(values[-1]/1000, 3))


def test(rows, key, timing=None, change=False, coord=None):
    """各场景单独统计误报与漏报。匹配任务以保留原内容为正，变化任务以人为修改为正。"""
    counter = Counter(tp=0, tn=0, fp=0, fn=0)
    for r in rows:
        expected = r["edit"] if change else not r["edit"]
        predicted = r[key]
        counter[("t" if expected == predicted else "f")+("p" if predicted else "n")] += 1
    out = dict(counter)
    out.update(n=len(rows), accuracy=round((counter["tp"]+counter["tn"])/len(rows), 5))
    if coord:
        out["bad_position"] = sum(bool(r[key]) and not r[coord] for r in rows if not r["edit"])
    if timing:
        out.update(latency([r[timing] for r in rows]))
    return out


def summarize(records):
    """要求完整试次和标签，核对变化接口与独立像素计数的一致性。"""
    rows = [r for r in records if r["type"] == "row"]
    frames = [r for r in records if r["type"] == "capture"]
    assert records[0]["type"] == "open" and records[-1]["type"] == "done"
    assert len(rows) == 8*12*8 and len(frames) == 8*9
    assert len({(r["page"],r["row"],r["mode"]) for r in rows}) == len(rows)
    assert len({(r["page"],r["mode"]) for r in frames}) == len(frames)
    assert all(r["edit"] == (r["mode"].lower().endswith("edit")) for r in rows)
    assert all((r["w"],r["h"]) == (1080,2400) for r in frames)
    assert sum(f["retry"]+1 for f in frames) == records[-1]["attempts"]
    for r in rows:
        if "pixels" in r:
            for limit in (1,10,100):
                assert r["changed"+str(limit)] == (r["pixels"] >= math.ceil(860*100*(limit/10000)))
    result = dict(open=records[0], first=frames[0], done=records[-1],
                  capture=latency([f["us"] for f in frames[1:]]),
                  fresh=latency([f["freshUs"] for f in frames[1:]]))
    for i in range(0,8,2):
        group = [r for r in rows if r["mode"] in MODES[i:i+2]]
        result[MODES[i]] = test(group,"hit","findUs",coord="position")
    exact = [r for r in rows if r["mode"] in MODES[4:6]]
    result["tint_zero"] = test(exact,"exact")
    fixed = [r for r in rows if r["mode"] in MODES[:2]]
    result["full"] = test(fixed,"fullHit","fullUs",coord="fullPosition")
    for limit in ("1","10","100"):
        result["diff"+limit] = test(fixed,"changed"+limit,"diffUs"+limit,True)
    for tol in ("12","48","96"):
        result["jpeg"+tol] = test(fixed,"jpeg"+tol,"jpegUs"+tol,coord="jpegPos"+tol)
    for key in ("findUs", "fullUs"):
        for tag in MODES[:2]:
            result[key+"_"+tag] = latency([r[key] for r in fixed if r["mode"] == tag])
    focused = [r for r in fixed if "focusUs" in r]
    if focused:
        assert len(focused) == 32
        result["focus"] = test(focused, "focusChanged", "focusUs", True)
        waits = [r for r in records if r["type"] == "wait"]
        assert len(waits) == 8 and all(w["ok"] for w in waits)
        result["wait"] = latency([w["us"] for w in waits])
    detail={}
    for label in sorted({r["group"] for r in fixed}):
        subset = [r for r in fixed if r["group"] == label]
        pixels = [r["pixels"] for r in subset if r["edit"]]
        detail[label] = dict(find=test(subset,"hit","findUs",coord="position"),
                             pixels=[min(pixels),max(pixels)],
                             changed=[sum(r["changed"+lim] for r in subset if r["edit"]) for lim in ("1","10","100")])
    result["groups"] = detail
    return result


if __name__ == "__main__":
    data = Path(os.environ.get("RC_PHONE_WORK",HERE))
    report = summarize([json.loads(s) for s in (data/"vision.jsonl").read_text(encoding="utf-8").splitlines()])
    (data/"vision-summary.json").write_text(json.dumps(report, indent=2)+"\n",encoding="utf-8")
    for key, metrics in report.items():
        if key != "groups":
            print(key, metrics)
    for label, v in report["groups"].items():
        print(label,v["find"]["accuracy"],v["pixels"],v["changed"])
