"""Analyze i18n key usage in the OAISS CHAIN frontend.

Classifies each locale key as:
  STATIC  - reachable via a literal t('a.b') / $t('a.b') / te('a.b') reference
  DYNAMIC - matches a template-literal prefix such as t(`ns.${x}`)
  ORPHAN  - neither (candidate for removal)

Also reports every dynamic prefix so a namespace is never wrongly declared orphan.
"""
from __future__ import annotations

import io
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / "oaiss-chain-frontend"
SRC = ROOT / "src"
LOCALES = SRC / "i18n" / "locales"


def flatten_locale(path: Path) -> list[str]:
    """Flatten a nested TS object literal into dotted keys."""
    keys: list[str] = []
    stack: list[str] = []
    for line in io.open(path, encoding="utf-8"):
        m_open = re.match(r"^(\s*)([A-Za-z0-9_]+):\s*\{\s*$", line)
        if m_open:
            stack.append(m_open.group(2))
            continue
        m_close = re.match(r"^(\s*)\},?\s*$", line)
        if m_close:
            if stack:
                stack.pop()
            continue
        m_leaf = re.match(r"^\s*([A-Za-z0-9_]+):\s*['\"`]", line)
        if m_leaf and stack:
            keys.append(".".join(stack + [m_leaf.group(1)]))
    return keys


def collect_source_text() -> str:
    parts: list[str] = []
    for pat in ("**/*.vue", "**/*.ts"):
        for f in SRC.rglob(pat):
            rel = f.relative_to(SRC).as_posix()
            if "__tests__" in rel or rel.startswith("i18n/locales/"):
                continue
            parts.append(io.open(f, encoding="utf-8", errors="ignore").read())
    return "\n".join(parts)


def main() -> None:
    zh = flatten_locale(LOCALES / "zh-CN.ts")
    en = flatten_locale(LOCALES / "en-US.ts")
    text = collect_source_text()

    # literal references: t('a.b') / $t('a.b') / te('a.b') / t("a.b")
    literal = set(re.findall(r"""[t$]\(\s*['"]([A-Za-z0-9_.]+)['"]""", text))
    # also bare string keys passed to helpers, e.g. hintKey: 'a.b'
    literal |= set(re.findall(r"""['"]([a-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)['"]""", text))

    # dynamic prefixes: t(`ns.${...}`) or t('ns.' + x)
    dyn_tpl = set(re.findall(r"`([A-Za-z0-9_.]+?)\$\{", text))
    dyn_cat = set(re.findall(r"""['"]([A-Za-z0-9_.]+?)['"]\s*\+""", text))
    dynamic_prefixes = dyn_tpl | dyn_cat

    def is_dynamic(key: str) -> bool:
        return any(key.startswith(p) for p in dynamic_prefixes if p)

    orphans = [k for k in zh if k not in literal and not is_dynamic(k)]

    print(f"zh keys={len(zh)}  en keys={len(en)}  symmetric={set(zh) == set(en)}")
    print(f"literal refs={len(literal)}  dynamic prefixes={len(dynamic_prefixes)}")
    print(f"orphans={len(orphans)}")

    by_ns: dict[str, int] = {}
    for k in orphans:
        by_ns[k.split(".")[0]] = by_ns.get(k.split(".")[0], 0) + 1
    print("\n--- orphan counts by namespace (top 20) ---")
    for ns, n in sorted(by_ns.items(), key=lambda kv: -kv[1])[:20]:
        total = sum(1 for k in zh if k.split(".")[0] == ns)
        print(f"  {ns:28s} {n:4d} / {total}")

    print("\n--- dynamic prefixes touching those namespaces ---")
    top = [ns for ns, _ in sorted(by_ns.items(), key=lambda kv: -kv[1])[:20]]
    for p in sorted(dynamic_prefixes):
        if p.split(".")[0] in top:
            print(f"  {p}")

    out = Path(__file__).resolve().parent / "_i18n_orphans.txt"
    out.write_text("\n".join(sorted(orphans)), encoding="utf-8")
    print(f"\nfull orphan list -> {out}")


if __name__ == "__main__":
    main()
