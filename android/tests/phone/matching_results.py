"""核验真机图像匹配的完整配对试次，仅归档数值与预定义标签。未指定工作目录时从归档复算。"""
from collections import Counter
import gzip
import json
import os
from pathlib import Path
from statistics import median


BASE = Path(__file__).resolve().parents[3] / "tests" / "redmi-matching-20261214"
PAGES = range(12)
HOLDOUT_START = 8
GROUPS = ("han", "han", "digits", "decimal", "punctuation", "latin",
          "small", "mixed", "table", "icon", "dot", "dense")
SINGLE_CHAR = (0, 1, 2, 5, 6, 7, 8, 11)
MODES = ("same", "move", "fontUp", "fontDown", "scaleUp", "scaleDown",
         "jpeg80", "jpeg55", "resampleJpeg", "fontJpeg")
CAPTURES = ("source", "same", "edit", "move", "moveEdit", "size", "sizeEdit",
            "smaller", "smallerEdit", "largerCard", "largerCardEdit", "smallerCard", "smallerCardEdit")
METHODS = ("exact", "robust")
SIZES = (14, 16, 18, 20, 22, 24, 28, 32)
DIGIT_MODES = ("same", "jpeg55", "fontJpeg55")
FIELDS = {
    "row": ("type", "page", "row", "group", "mode", "edit", "exact", "robust",
            "exactUs", "robustUs", "first"),
    "capture": ("type", "page", "mode", "us", "retry"),
    "done": ("type", "totalUs"),
    "digit": ("type", "px", "transform", "a", "b", "exact", "robust", "exactUs", "robustUs"),
}


def read_records(lines):
    """从 UTF-8 JSONL 读取本试次的数值记录，略过无关事件，拒绝重复、错标或越界的样本。"""
    records = []
    rows = set()
    captures = set()
    done = False
    digits = set()
    for line_number, line in enumerate(lines, 1):
        if not line.strip():
            continue
        obj = json.loads(line)
        kind = obj.get("type")
        if kind not in FIELDS:
            continue
        where = f"第 {line_number} 行"
        if done and kind != "digit":
            raise ValueError(f"{where} 出现结束标识后的记录")
        missing = set(FIELDS[kind]).difference(obj)
        if missing:
            raise ValueError(f"{where} 缺失字段 {sorted(missing)}")
        item = {k: obj[k] for k in FIELDS[kind]}
        for key, value in item.items():
            if key in ("page", "row", "retry", "us", "px", "a", "b", "transform") or key.endswith("Us"):
                if type(value) is not int or value < 0:
                    raise ValueError(f"{where} {key} 须为非负整数")
        if kind == "digit":
            key = tuple(item[k] for k in ("px", "transform", "a", "b"))
            if (not done or key in digits or item["px"] not in SIZES or item["transform"] >= len(DIGIT_MODES)
                    or max(item["a"], item["b"]) > 9 or any(type(item[k]) is not bool for k in METHODS)):
                raise ValueError(f"{where} 数字样本不合法或重复 {key}")
            digits.add(key)
        elif kind == "done":
            done = True
        else:
            page, mode = item["page"], item["mode"]
            if page not in PAGES:
                raise ValueError(f"{where} 未知页码 {page}")
            if kind == "capture":
                key = page, mode
                if mode not in CAPTURES or key in captures:
                    raise ValueError(f"{where} 帧模式错误或重复 {key}")
                captures.add(key)
            else:
                row = item["row"]
                if row >= len(GROUPS) or item["group"] != GROUPS[row]:
                    raise ValueError(f"{where} 测试行与类别不符")
                if item["first"] not in METHODS or any(type(item[k]) is not bool for k in ("edit", *METHODS)):
                    raise ValueError(f"{where} 调用次序或布尔标签无效")
                key = page, row, mode, item["edit"]
                if mode not in MODES or key in rows:
                    raise ValueError(f"{where} 样本模式错误或重复 {key}")
                rows.add(key)
        records.append(item)
    if len(digits) != len(SIZES)*len(DIGIT_MODES)*100:
        raise ValueError("单数字替换矩阵不完整")
    if not done:
        raise ValueError("试次没有结束标识")
    for page in PAGES:
        for mode in CAPTURES:
            if (page, mode) not in captures:
                raise ValueError(f"缺失帧 page={page} mode={mode}")
        for row in range(len(GROUPS)):
            for mode in MODES:
                for edit in (False, True):
                    if (page, row, mode, edit) not in rows:
                        raise ValueError(f"配对不完整 page={page} row={row} mode={mode} edit={edit}")
    return records


def latency(durations):
    """合并原始微秒数后取中位数和最近秩法 P95，空组返回空分位数。"""
    values = sorted(durations)
    n = len(values)
    return dict(n=n, p50_us=median(values) if n else None,
                p95_us=values[(95*n - 1)//100] if n else None)


def metrics(rows, method):
    """内容不变为阳性。按实际返回值分开命中及未命中耗时，保留全部误报、漏报。"""
    tp = tn = fp = fn = 0
    hit, miss = [], []
    for row in rows:
        matched = row[method]
        (hit if matched else miss).append(row[method + "Us"])
        if matched:
            if row["edit"]:
                fp += 1
            else:
                tp += 1
        elif row["edit"]:
            tn += 1
        else:
            fn += 1
    return dict(**latency(hit + miss), tp=tp, tn=tn, fp=fp, fn=fn,
                accuracy=round((tp + tn)/len(rows), 6),
                recall=round(tp/(tp + fn), 6), specificity=round(tn/(tn + fp), 6),
                hit=latency(hit), miss=latency(miss))


def breakdown(rows, method):
    """仅用于双标签齐全的子集，每个模式和总计均直接从原始调用计算。"""
    return dict(all=metrics(rows, method),
                by_mode={mode: metrics([r for r in rows if r["mode"] == mode], method)
                         for mode in MODES})


def summarize(rows, method):
    """单字和留出分组独立统计，误判用模式、错误种类和内容类别定位，调用顺序只比较耗时。"""
    result = breakdown(rows, method)
    result["by_group"] = {label: metrics([r for r in rows if r["group"] == label], method)
                          for label in dict.fromkeys(GROUPS)}
    single = [r for r in rows if r["row"] in SINGLE_CHAR]
    held = [r for r in rows if r["page"] >= HOLDOUT_START]
    result["single_char"] = breakdown(single, method)
    result["development"] = metrics([r for r in rows if r["page"] < HOLDOUT_START], method)
    result["holdout"] = breakdown(held, method)
    result["holdout"]["single_char"] = metrics([r for r in held if r["row"] in SINGLE_CHAR], method)
    result["latency_by_order"] = {
        label: latency(r[method + "Us"] for r in rows if (r["first"] == method) == first)
        for label, first in (("first", True), ("second", False))
    }
    errors = {}
    for row in rows:
        if row[method] == row["edit"]:
            category = "fp" if row["edit"] else "fn"
            counts = errors.setdefault(row["mode"], {}).setdefault(category, Counter())
            counts[row["group"]] += 1
    result["errors_by_mode"] = errors
    return result


def digit_matrix(digits, method):
    """单列每种字号、压缩和字号叠加的全部数字对，避免 9 倍负样本抬高总准确率。"""
    result = {"all": metrics(digits, method)}
    for px in SIZES:
        group = [r for r in digits if r["px"] == px]
        result[str(px)] = {"all": metrics(group, method)}
        for i, mode in enumerate(DIGIT_MODES):
            rows = [r for r in group if r["transform"] == i]
            item = metrics(rows, method)
            item["errors"] = [[r["a"], r["b"]] for r in rows if r[method] == r["edit"]]
            result[str(px)][mode] = item
    return result


def report(records):
    """从唯一完整试次给出两种方法和采集指标，计时单位为微秒，比例取值为 0 到 1。"""
    rows = [r for r in records if r["type"] == "row"]
    frames = [r for r in records if r["type"] == "capture"]
    capture = latency(f["us"] for f in frames)
    capture.update(first_us=frames[0]["us"], retries=sum(f["retry"] for f in frames),
                   retried_frames=sum(f["retry"] > 0 for f in frames))
    digits = [dict(r, edit=r["a"] != r["b"]) for r in records if r["type"] == "digit"]
    main_time = next(r["totalUs"] for r in records if r["type"] == "done")
    return dict(n=len(rows), total_us=main_time, capture=capture,
                digits={m: digit_matrix(digits, m) for m in METHODS},
                positive="unchanged content", development_pages=[0, 7], holdout_pages=[8, 11],
                single_char_rows=SINGLE_CHAR, **{method: summarize(rows, method) for method in METHODS})


def main():
    """有工作目录时核验并写无时间戳、无原文件名的压缩样本，否则从仓库归档重建摘要。"""
    work = os.environ.get("RC_PHONE_WORK")
    archive = BASE.with_suffix(".jsonl.gz")
    if work:
        with (Path(work) / "matching.jsonl").open(encoding="utf-8") as src:
            records = read_records(src)
    else:
        with gzip.open(archive, "rt", encoding="utf-8") as src:
            records = read_records(src)
    result = report(records)
    if work:
        with archive.open("wb") as raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as dst:
            for record in records:
                line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
                dst.write((line + "\n").encode("utf-8"))
    with BASE.with_suffix(".json").open("w", encoding="utf-8", newline="\n") as dst:
        json.dump(result, dst, ensure_ascii=False, indent=2)
        dst.write("\n")
    print("capture", result["capture"])
    for method in METHODS:
        method_report = result[method]
        print(method, method_report["all"])
        for mode, block in method_report["by_mode"].items():
            print(mode, "acc", block["accuracy"], "fp", block["fp"], "fn", block["fn"],
                  "us P50/P95", block["p50_us"], block["p95_us"])
        print("single_char", method_report["single_char"]["all"])
        print("holdout", method_report["holdout"]["all"])
        print("digits", result["digits"][method]["all"])


if __name__ == "__main__":
    main()
