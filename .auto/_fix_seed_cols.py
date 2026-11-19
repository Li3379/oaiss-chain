"""Strip the ten dead columns from the three seed INSERTs in V2__seed_data.sql."""
from __future__ import annotations

import io
from pathlib import Path

P = Path("oaiss-chain-backend/src/main/resources/db/migration/V2__seed_data.sql")
s = io.open(P, encoding="utf-8").read()


def drop_cols(text: str, cols: list[str]) -> str:
    """Remove named columns from an INSERT column list and their values from rows."""
    start = text.index("INSERT INTO")
    open_paren = text.index("(", start)
    close_paren = text.index(")", open_paren)
    header = text[open_paren + 1:close_paren]
    names = [c.strip().strip("`") for c in header.split(",")]
    idxs = [i for i, n in enumerate(names) if n in cols]

    new_header = ", ".join(
        f"`{n}`" for i, n in enumerate(names) if i not in idxs
    )
    out = text[:open_paren + 1] + new_header + text[close_paren:]

    # Recompute the header's closing paren: the header length changed.
    close_paren = out.index(")", open_paren)
    vstart = out.index("VALUES", close_paren) + len("VALUES")
    lines = out[vstart:].splitlines(keepends=True)
    rebuilt: list[str] = []
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("(") and stripped.endswith(("),", ");")):
            body = stripped[1:stripped.rindex(")")]
            tail = stripped[stripped.rindex(")") + 1:]
            vals = _split_top_level(body)
            kept = [v for i, v in enumerate(vals) if i not in idxs]
            indent = line[: len(line) - len(line.lstrip())]
            rebuilt.append(f"{indent}({', '.join(kept)}){tail}\n")
        else:
            rebuilt.append(line)
    return out[:vstart] + "".join(rebuilt)


def _split_top_level(body: str) -> list[str]:
    vals: list[str] = []
    depth = 0
    cur = ""
    in_str = False
    for ch in body:
        if ch == "'" and not in_str:
            in_str = True
            cur += ch
            continue
        if ch == "'" and in_str:
            in_str = False
            cur += ch
            continue
        if not in_str:
            if ch in "([":
                depth += 1
            elif ch in ")]":
                depth -= 1
            elif ch == "," and depth == 0:
                vals.append(cur.strip())
                cur = ""
                continue
        cur += ch
    if cur.strip():
        vals.append(cur.strip())
    return vals


targets = [
    (["region_code", "enterprise_category"],
     "INSERT INTO `enterprise`"),
    (["qualification_no", "reviewable_industries"],
     "INSERT INTO `reviewer`"),
    (["org_code", "org_type", "supervision_scope"],
     "INSERT INTO `third_party_org`"),
]

for cols, anchor in targets:
    i = s.index(anchor)
    # isolate the statement (through its terminating ";\n")
    j = s.index(";\n", i) + 2
    stmt = s[i:j]
    s = s[:i] + drop_cols(stmt, cols) + s[j:]
    print(f"{anchor}: dropped {cols}")

# Fix the now-stale explanatory comments
s = s.replace(
    "-- 故本段列清单只有企业档案字段 + region_code + enterprise_category。",
    "-- 故本段列清单只有企业档案字段。\n"
    "-- 2026-11-19 死重切除：region_code / enterprise_category 全仓零读写，"
    "已随列删除。",
)
s = s.replace(
    "关于 region_code 与 enterprise_category 的取值依据（不是编造）：",
    "（历史注记）region_code 与 enterprise_category 已于 2026-11-19 随死重切除移除；"
    "原取值依据：",
)

io.open(P, "w", encoding="utf-8", newline="").write(s)
print("remaining dead col refs:",
      [c for c in ("region_code", "enterprise_category", "org_code", "org_type",
                   "supervision_scope", "qualification_no", "reviewable_industries")
       if f"`{c}`" in s])
