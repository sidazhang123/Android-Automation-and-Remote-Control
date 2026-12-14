"""复算本次真机基准的全部结果。输入为无截图、无身份信息的压缩 JSONL，输出为各组汇总。"""
from pathlib import Path
import json
import gzip
from summarize import latency, summarize, test, MODES

DIR = Path(__file__).resolve().parents[3] / "tests"
DATA = DIR / "redmi-vision-20261214.jsonl.gz"


def pooled(trials):
    """逐轮验证完整性，随后合并原始样本再计算分位数，不对各轮 P95 取平均。"""
    summaries = [summarize(trial) for trial in trials]
    rows = [r for trial in trials for r in trial if r["type"] == "row"]
    frames = [r for trial in trials for r in trial if r["type"] == "capture"]
    waits = [r for trial in trials for r in trial if r["type"] == "wait"]
    warm = [r for r in frames if r["page"] != 0 or r["mode"] != "source"]
    fixed = [r for r in rows if r["mode"] in ("same","edit")]
    result = dict(trials=len(summaries), frames=len(frames), row_observations=len(rows),
                  stale=sum(r["retry"] for r in frames),
                  open_ms=[s["open"]["us"]/1000 for s in summaries],
                  first_ms=[s["first"]["us"]/1000 for s in summaries],
                  capture=latency([r["us"] for r in warm]),
                  fresh=latency([r["freshUs"] for r in warm]))
    for i in range(0,8,2):
        group = [r for r in rows if r["mode"] in MODES[i:i+2]]
        result[MODES[i]] = test(group,"hit","findUs",coord="position")
    result["exact_tint"] = test([r for r in rows if r["mode"] in MODES[4:6]],"exact")
    result["full"] = test(fixed,"fullHit","fullUs",coord="fullPosition")
    for limit in ("1","10","100"):
        result["diff"+limit] = test(fixed,"changed"+limit,"diffUs"+limit,True)
    for tol in ("12","48","96"):
        result["jpeg"+tol] = test(fixed,"jpeg"+tol,"jpegUs"+tol,coord="jpegPos"+tol)
    if waits:
        result["wait"] = latency([r["us"] for r in waits])
        result["focus"] = test([r for r in fixed if "focusUs" in r],"focusChanged","focusUs",True)
    for key in ("findUs","fullUs"):
        for mode in ("same","edit"):
            result[key+"_"+mode] = latency([r[key] for r in fixed if r["mode"] == mode])
    result["misses"] = sorted({(r["page"],r["row"],r["mode"]) for r in rows
                              if r["mode"] in ("same","move","tint") and not r["hit"]})
    result["groups"] = {}
    for label in sorted({r["group"] for r in fixed}):
        subset = [r for r in fixed if r["group"] == label]
        pixels = [r["pixels"] for r in subset if r["edit"]]
        result["groups"][label] = dict(find=test(subset,"hit","findUs",coord="position"),
                pixels=[min(pixels),max(pixels)],
                changed=[sum(r["changed"+lim] for r in subset if r["edit"]) for lim in ("1","10","100")])
    return result


def read_trials():
    """以独立的开镜像记录分割试次，按是否主动留出稳定时间分组。"""
    trials = []
    with gzip.open(DATA, "rt", encoding="utf-8") as f:
        for line in f:
            obj = json.loads(line)
            if obj["type"]=="open":
                trials.append([])
            trials[-1].append(obj)
    return trials


def report():
    """返回无个人信息的原始结果汇总。"""
    trials = read_trials()
    by_mode = {"normal":[], "stable":[]}
    for trial in trials:
        settled = any(r["type"]=="stabilized" for r in trial)
        by_mode["stable" if settled else "normal"].append(trial)
    return {mode:pooled(group) for mode,group in by_mode.items() if group}


if __name__ == "__main__":
    print(json.dumps(report(), indent=2, ensure_ascii=False))
