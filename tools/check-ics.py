#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""check-ics.py —— 课表导出的 .ics 文件格式校验器（RFC 5545 关键约束）。

用法：
    python tools/check-ics.py <file.ics>

为什么要有它：手机日历对 .ics 的容错程度不一样——同样的文件，华为能导入、
小米可能直接报「无法识别」，原因通常是换行、行折叠、必填属性这类低级问题。
本脚本不依赖 Android 工程，只做静态检查，方便在导出逻辑改动后跑一遍。

只管「格式是否合法」，不管业务是否正确（课程名对不对、时间对不对不归它管）。

退出码：
    0  全部检查通过
    1  存在检查项失败（或文件读不出来 / 用法错误）
"""

import sys
import unicodedata

# RFC 5545 规定一行（含 CRLF 之前的内容）不应超过 75 个八位组（字节）。
MAX_LINE_BYTES = 75

# 每条 VEVENT 必须出现的属性。
REQUIRED_EVENT_PROPS = ("UID", "DTSTAMP", "DTSTART")


class Report:
    """收集 [ok]/[bad] 结果，最后统一打印。"""

    def __init__(self):
        self.items = []  # (bool ok, str message)

    def ok(self, message):
        self.items.append((True, message))

    def bad(self, message):
        self.items.append((False, message))

    def dump(self):
        for is_ok, message in self.items:
            print(("[ok] " if is_ok else "[bad] ") + message)
        failed = sum(1 for is_ok, _ in self.items if not is_ok)
        passed = len(self.items) - failed
        print("-" * 40)
        print("通过 %d 项，失败 %d 项" % (passed, failed))
        return failed == 0


def read_ics(path, report):
    """读原始字节，返回 (bytes, text)；读不出来返回 (None, None)。"""
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError as e:
        report.bad("读不到文件：%s（%s）" % (path, e))
        return None, None

    if not data:
        report.bad("文件是空的")
        return data, ""

    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as e:
        report.bad("不是合法 UTF-8：第 %d 字节附近（%s）" % (e.start, e.reason))
        return data, None

    report.ok("文件可读，UTF-8 解码成功（%d 字节）" % len(data))
    return data, text


def check_line_endings(data, report):
    """所有行必须以 CRLF 结尾：不能有孤立 LF，也不能有孤立 CR。"""
    stray_lf = []
    stray_cr = []
    for i, b in enumerate(data):
        if b == 0x0A and (i == 0 or data[i - 1] != 0x0D):
            stray_lf.append(i)
        elif b == 0x0D and (i + 1 >= len(data) or data[i + 1] != 0x0A):
            stray_cr.append(i)

    if stray_lf:
        report.bad("存在 %d 处孤立 \\n（第 %s 字节），RFC 5545 要求行尾是 \\r\\n"
                   % (len(stray_lf), ", ".join(str(i) for i in stray_lf[:5])))
    else:
        report.ok("没有孤立 \\n")

    if stray_cr:
        report.bad("存在 %d 处孤立 \\r（第 %s 字节）"
                   % (len(stray_cr), ", ".join(str(i) for i in stray_cr[:5])))
    else:
        report.ok("没有孤立 \\r")

    if data and not data.endswith(b"\r\n"):
        report.bad("文件最后一行没有以 \\r\\n 结尾")
    elif data:
        report.ok("文件以 \\r\\n 结尾")


def split_physical_lines(data):
    """按 CRLF 切物理行；返回 (lines, 是否有尾部 CRLF)。"""
    parts = data.split(b"\r\n")
    if parts and parts[-1] == b"":
        return parts[:-1], True
    return parts, False


def parse_property(line):
    """把一条逻辑行解析成 (名字大写, 参数原文, 值)；格式不对返回 None。"""
    # 冒号前是「名字[;参数=值...]」。值里允许出现冒号，所以只切第一个。
    idx = line.find(":")
    if idx <= 0:
        return None
    head, value = line[:idx], line[idx + 1:]
    name, _, params = head.partition(";")
    name = name.strip()
    if not name:
        return None
    # 名字只能是 ASCII 字母/数字/连字符（RFC 5545 的 name = 1*ALPHA / 1*DIGIT / "-"）。
    for ch in name:
        if not (ch.isascii() and (ch.isalnum() or ch == "-")):
            return None
    return name.upper(), params, value


def check_physical_lines(lines, report):
    """逐物理行检查字节长度，以及「超长必须折叠」这条。"""
    overlong = []
    bad_fold = []
    for i, raw in enumerate(lines):
        n = len(raw)
        if n > MAX_LINE_BYTES:
            overlong.append((i, n))
            nxt = lines[i + 1] if i + 1 < len(lines) else b""
            if not nxt.startswith(b" "):
                bad_fold.append((i, n))

    if overlong:
        preview = ", ".join("第 %d 行 %d 字节" % (i + 1, n) for i, n in overlong[:5])
        report.bad("%d 行超过 %d 字节（%s）" % (len(overlong), MAX_LINE_BYTES, preview))
    else:
        report.ok("所有物理行都不超过 %d 字节" % MAX_LINE_BYTES)

    if bad_fold:
        preview = ", ".join("第 %d 行 %d 字节" % (i + 1, n) for i, n in bad_fold[:5])
        report.bad("%d 行超长却没有折叠续行（续行须以空格开头）：%s" % (len(bad_fold), preview))
    else:
        report.ok("超长行都有合法的折叠续行")


def unfold(lines, report):
    """把物理行合并成逻辑行：续行 = 以空格开头，去掉这个前导空格后拼到上一行。

    返回 (逻辑行列表, 逻辑行对应的起始物理行号)，逻辑行已按 UTF-8 解码。
    """
    logical = []      # [(text, lineno)]
    buf = None
    buf_start = 0

    for i, raw in enumerate(lines):
        try:
            line = raw.decode("utf-8")
        except UnicodeDecodeError:
            # 物理行检查阶段已经报过编码问题，这里不再重复。
            line = raw.decode("utf-8", "replace")

        if raw.startswith(b" "):
            if buf is None:
                report.bad("第 %d 行以空格开头，但上面没有可续的折叠行" % (i + 1))
                buf = line[1:]
                buf_start = i + 1
                continue
            buf += line[1:]
            continue

        if buf is not None:
            logical.append((buf, buf_start))
        buf = line
        buf_start = i + 1

    if buf is not None:
        logical.append((buf, buf_start))

    return logical


def check_structure(logical, report):
    """检查 VCALENDAR 开头结尾、VERSION/PRODID、VEVENT 配对与必填属性。"""
    props = []  # [(name, params, value, lineno)]

    if not logical:
        report.bad("没有可解析的内容行")
        return

    first_text = logical[0][0]
    last_text = logical[-1][0]
    if first_text.strip().upper() == "BEGIN:VCALENDAR":
        report.ok("首行是 BEGIN:VCALENDAR")
    else:
        report.bad("首行不是 BEGIN:VCALENDAR，而是：%r" % first_text[:60])

    if last_text.strip().upper() == "END:VCALENDAR":
        report.ok("最后一行是 END:VCALENDAR")
    else:
        report.bad("最后一行不是 END:VCALENDAR，而是：%r" % last_text[:60])

    parse_errors = []   # 「名字[;参数]:值」都解析不了的行
    pair_errors = []    # END 与最近的 BEGIN 对不上
    depth = 0
    stack = []
    events = []          # [{prop: [values]}]
    current = None
    begin_vevent = 0
    end_vevent = 0

    for text, lineno in logical:
        parsed = parse_property(text)
        if parsed is None:
            # 典型情况：折叠被破坏，续行没有以空格开头，于是半截中文变成了「属性行」。
            parse_errors.append((lineno, text[:40]))
            continue
        name, params, value = parsed
        props.append((name, params, value, lineno))

        if name == "BEGIN":
            stack.append(value.strip().upper())
            depth += 1
            if value.strip().upper() == "VEVENT":
                begin_vevent += 1
                current = {}
                events.append(current)
        elif name == "END":
            closing = value.strip().upper()
            if not stack or stack[-1] != closing:
                pair_errors.append("第 %d 行 END:%s 与最近的 BEGIN 对不上" % (lineno, closing))
            else:
                stack.pop()
                depth -= 1
            if closing == "VEVENT":
                end_vevent += 1
                current = None
        elif current is not None:
            current.setdefault(name, []).append((value, lineno))

    if parse_errors:
        preview = "；".join("第 %d 行 %r" % (ln, t) for ln, t in parse_errors[:5])
        report.bad("%d 行不是合法的「名字[;参数]:值」格式（常见于折叠被截断）：%s"
                   % (len(parse_errors), preview))
    else:
        report.ok("所有内容行都是合法的「名字[;参数]:值」格式")

    if stack or pair_errors:
        details = list(pair_errors)
        if stack:
            details.append("还有 %d 个 BEGIN 没有对应的 END：%s"
                           % (len(stack), "/".join(stack)))
        report.bad("BEGIN / END 不配对：" + "；".join(details[:5]))
    else:
        report.ok("BEGIN / END 层级配对正确")

    # VCALENDAR 顶层属性。
    top_names = [p[0] for p in props]
    version_ok = any(p[0] == "VERSION" and p[2].strip() == "2.0" for p in props)
    if version_ok:
        report.ok("存在 VERSION:2.0")
    else:
        report.bad("缺少 VERSION:2.0")

    if "PRODID" in top_names:
        report.ok("存在 PRODID")
    else:
        report.bad("缺少 PRODID（日历来源标识，手机日历用它显示来源）")

    # VEVENT 配对。
    if begin_vevent == end_vevent and begin_vevent > 0:
        report.ok("BEGIN:VEVENT 与 END:VEVENT 数量一致（%d 条）" % begin_vevent)
    else:
        report.bad("BEGIN:VEVENT %d 条，END:VEVENT %d 条（必须一致且非零）"
                   % (begin_vevent, end_vevent))

    if not events:
        return

    # 每条事件必填属性。
    missing = []
    for idx, ev in enumerate(events, start=1):
        lack = [p for p in REQUIRED_EVENT_PROPS if p not in ev]
        if lack:
            missing.append("第 %d 条缺 %s" % (idx, "/".join(lack)))
    if missing:
        report.bad("有事件缺必填属性：%s" % "；".join(missing[:5]))
    else:
        report.ok("每条 VEVENT 都有 UID / DTSTAMP / DTSTART")

    # SUMMARY 里不能出现真实换行（折叠是物理换行，合并后必须还是单行）。
    broken_summary = []
    for idx, ev in enumerate(events, start=1):
        for value, lineno in ev.get("SUMMARY", []):
            if "\n" in value or "\r" in value:
                broken_summary.append((idx, lineno))
    if broken_summary:
        report.bad("SUMMARY 里出现裸换行：%s" % "，".join(
            "第 %d 条第 %d 行" % (i, ln) for i, ln in broken_summary[:5]))
    else:
        report.ok("SUMMARY 中没有裸换行（长标题应靠折叠续行，而不是换行符）")

    # 顺带确认事件不是空壳（只有属性、连标题都没有），空事件导入后是「无标题日程」。
    empty_summary = [i for i, ev in enumerate(events, start=1) if "SUMMARY" not in ev]
    if empty_summary:
        report.bad("有 %d 条事件没有 SUMMARY：%s"
                   % (len(empty_summary), empty_summary[:5]))
    else:
        report.ok("每条事件都有 SUMMARY")


def main(argv):
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass

    if len(argv) != 2:
        print("用法：python tools/check-ics.py <file.ics>")
        return 1

    path = argv[1]
    print("检查文件：%s" % path)
    report = Report()
    data, text = read_ics(path, report)
    if data is None:
        return 1

    # 行尾先查，后面切行才有意义（切 CRLF 是行尾有问题时也能继续给出更多信息）。
    check_line_endings(data, report)

    lines, _ = split_physical_lines(data)
    check_physical_lines(lines, report)

    logical = unfold(lines, report)
    if text is None:
        report.bad("编码不合法，结构检查已跳过")
    else:
        check_structure(logical, report)

    return 0 if report.dump() else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))