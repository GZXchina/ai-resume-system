#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
模型效果评测（v1.7）：
  1) 评分一致性 —— 同一用例对生产模型重复采样，统计均值/标准差/极差/一致率；
  2) 建议质量 —— 结构合法率、条数、缺失关键词提及率、动作词覆盖、重复度、长度合规 6 项客观指标；
  3) 多模型对比 —— 多个模型跑同一批用例，比较分数、耗时、token、失败率与质量分。

用法：
  python model_eval.py                       # 默认 4 个候选模型 × 3 用例，一致性采样 3 次
  python model_eval.py --models "cn:a,cn:b"  # 指定模型
  python model_eval.py --runs 5              # 一致性采样次数
  python model_eval.py --list                # 仅列出可用模型

依赖：仅 Python 标准库；需环境变量 AI_API_KEY（AI_ENDPOINT 可选，默认内网网关）。
输出：scripts/eval_results/model_eval_<时间戳>.json（结论汇总到 docs/模型评测报告-AI简历优化系统.md）。
"""
import argparse            # 解析 --models / --runs / --list
import json                # 构造请求体、解析模型返回、落盘结果
import os                  # 读取环境变量
import re                  # 清理模型返回里的 ```json 代码围栏
import statistics          # 计算均值/标准差
import sys                 # 退出码与标准输出编码设置
import time                # 计时与请求间隔
import urllib.error        # 捕获 HTTPError 取出错误信息
import urllib.request      # 标准库 HTTP 客户端，免第三方依赖
from datetime import datetime  # 生成结果文件名时间戳
from pathlib import Path       # 以路径对象方式拼接与创建目录

sys.stdout.reconfigure(encoding="utf-8")  # 避免 Windows 控制台按 GBK 输出中文时抛 UnicodeEncodeError

ROOT = Path(__file__).resolve().parent.parent   # server 目录（脚本在 server/scripts 下）
PROJECT_ROOT = ROOT.parent                      # 项目根，当前未直接使用，保留便于扩展
RESULT_DIR = ROOT / "scripts" / "eval_results"   # 评测结果 JSON 的输出目录
KEY = os.environ.get("AI_API_KEY", "")          # 密钥只从环境变量读取，不落仓库
BASE = os.environ.get("AI_ENDPOINT", "http://ai-gateway.example.com/v1").rstrip("/")  # 网关地址，去掉末尾斜杠便于拼路径

# 与 AiClient.buildPrompt / SYSTEM_PROMPT 保持一致；脚本启动时做一致性守卫
SYSTEM_PROMPT = (
    "你是简历优化助手。只输出 JSON，不要输出任何其他文字。JSON 结构："
    '{"score":0-100整数,"missing":["缺失关键词"],'
    '"suggestions":[{"module":"模块名","level":"high|medium|low","text":"建议内容"}]}'
)

# 可执行动作词表：用于判断建议是否「可操作」，命中任一即计为行动型建议
ACTION_WORDS = ["补充", "添加", "改为", "改写", "量化", "突出", "增加", "完善", "调整",
                "优化", "明确", "列出", "加强", "加入", "替换", "精简", "展开", "说明",
                "补充说明", "重写", "强调", "合并", "细化", "提现", "体现"]

# ---------------- 测试用例（覆盖：高匹配 / 部分匹配 / 跨领域低匹配） ----------------
# 三个用例代表不同匹配档位，用于观察模型分数与建议是否随匹配度合理变化
CASES = [
    {
        "id": "case1",                                     # 用例编号，结果里作为行标识
        "label": "Java 后端 · 高匹配",                       # 中文标签，报告与日志中展示
        "jd": "负责电商订单系统后端开发。要求：熟悉 Java、Spring Boot、MySQL、Redis，"
              "了解消息队列与分布式事务，具备高并发场景优化经验。",  # 岗位描述原文
        "keywords": ["Java", "Spring Boot", "MySQL", "Redis", "消息队列"],  # JD 关键词，用于比对缺失项
        "resume": "陈明远，软件工程本科。技能：Java、Spring Boot、MySQL、Redis、Docker。"  # 简历原文（贴合 JD）
                  "项目一：在线考试系统，负责题库与组卷模块，使用 Spring Boot 与 MySQL，"
                  "QPS 峰值 300，接口平均耗时 120ms。项目二：校园二手交易平台，"
                  "负责订单模块，引入 Redis 缓存热点数据。",
    },
    {
        "id": "case2",
        "label": "前端方向 · 部分匹配",
        "jd": "负责数据可视化大屏前端开发。要求：熟练掌握 Vue3、TypeScript、ECharts，"
              "熟悉 CSS 动画与性能优化，了解 Webpack/Vite 构建。",
        "keywords": ["Vue3", "TypeScript", "ECharts", "CSS 动画", "Vite"],
        "resume": "李思远，计算机科学与技术本科。技能：JavaScript、Vue、CSS、HTML、Node.js。"  # 技能部分重合，缺 TS/ECharts
                  "项目：社团活动管理小程序，负责活动列表与报名表单页面，"
                  "使用 Vue 组件化开发，完成移动端适配。",
    },
    {
        "id": "case3",
        "label": "数据方向 · 跨领域低匹配",
        "jd": "负责用户增长数据分析。要求：精通 Python 与 SQL，熟练使用 Hive/Spark 做离线分析，"
              "掌握 A/B 实验设计与埋点体系，有 Tableau 或 Superset 报表经验。",
        "keywords": ["Python", "SQL", "Hive", "A/B 实验", "Tableau"],
        "resume": "王远航，软件工程本科。技能：Java、Spring Boot、MySQL、Linux。"  # 与 JD 几乎无交集，预期低分
                  "项目：图书管理系统，负责借阅流程后端接口，使用 Spring Boot 与 MySQL，"
                  "编写过常用查询 SQL 与统计页面。",
    },
]

DEFAULT_MODELS = ["cn:deepseek-v4.1-flash", "cn:glm-5.3-flash", "cn:kimi-k2.5", "cn:hy4-preview"]  # 默认候选模型
PROBE_TIMEOUT = 60                                    # 可用性探测的超时秒数，比正式调用短以加快失败收敛


def check_prompt_consistency():
    """守卫：确认评测 prompt 与 AiClient.java 中的生产 prompt 一致，避免评错对象。"""
    # 直接读生产代码源文件，作为「评测口径与线上一致」的唯一依据
    src = (ROOT / "src" / "main" / "java" / "cn" / "course" / "airesume" / "analysis" / "AiClient.java").read_text(encoding="utf-8")
    checks = [                                        # (需在源码中出现的关键片段, 所属方法/常量名)
        ("你是简历优化助手。只输出 JSON", "SYSTEM_PROMPT"),
        ("【岗位 JD】", "buildPrompt"),
        ("【JD 关键词】", "buildPrompt"),
        ("【简历内容】", "buildPrompt"),
        ("score 为匹配度（0-100）", "buildPrompt"),
        ("suggestions 按模块给出 2-5 条可执行修改建议", "buildPrompt"),
    ]
    missing = [name for frag, name in checks if frag not in src]  # 收集缺失片段对应的位置名
    return missing                                                # 空列表代表完全一致


def build_user_prompt(case):
    # 拼装 user 消息：与生产 buildPrompt 的段落标题保持一致，模型行为才具可比性
    return ("请分析以下简历与岗位 JD 的匹配程度。\n\n【岗位 JD】\n" + case["jd"]
            + "\n\n【JD 关键词】\n" + "、".join(case["keywords"])   # 关键词用顿号拼接，与生产提示一致
            + "\n\n【简历内容】\n" + case["resume"]
            + "\n\n要求：score 为匹配度（0-100）；missing 列出 JD 关键词中简历未覆盖的项；"
              "suggestions 按模块给出 2-5 条可执行修改建议。")


def call_model(model, case, timeout=90):
    """调用一次分析；返回 dict(ok, score, missing, suggestions, seconds, usage, error)。"""
    body = {                                          # OpenAI 兼容的 chat/completions 请求体
        "model": model,                               # 目标模型 id
        "temperature": 0.3,                           # 低温度减少随机性，便于比较一致性
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},          # 系统提示：约束只输出 JSON
            {"role": "user", "content": build_user_prompt(case)},   # 用户提示：JD + 关键词 + 简历
        ],
    }
    req = urllib.request.Request(BASE + "/chat/completions",     # 网关路径
                                 data=json.dumps(body).encode(), method="POST")
    req.add_header("Authorization", "Bearer " + KEY)             # 网关鉴权
    req.add_header("Content-Type", "application/json")
    t0 = time.time()                                             # 记录请求起始时刻，用于统计耗时
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:  # 发送请求
            d = json.loads(r.read().decode())                    # 解析整体响应
        seconds = round(time.time() - t0, 2)                     # 本次调用耗时（秒）
        content = d["choices"][0]["message"]["content"]          # 取模型输出的文本
        content = re.sub(r"(?s)```json\s*", "", content).replace("```", "").strip()  # 去掉 Markdown 代码围栏
        obj = json.loads(content)                                # 期望是纯 JSON
        if "score" not in obj or "suggestions" not in obj:       # 缺关键字段视为不合规
            return {"ok": False, "error": "missing score/suggestions", "seconds": seconds}
        sugg = [s for s in obj.get("suggestions", []) if s.get("text")]  # 过滤掉没有正文的空建议
        if not sugg:                                             # 一条有效建议都没有也算失败
            return {"ok": False, "error": "no valid suggestions", "seconds": seconds}
        return {
            "ok": True, "score": int(obj["score"]), "seconds": seconds,   # 分数转 int，避免浮点影响统计
            "missing": [str(m) for m in obj.get("missing", [])],          # 缺失关键词统一转字符串
            "suggestions": sugg,
            # 只取三个 token 计数字段，缺失时为 None，后续汇总再兜底为 0
            "usage": {k: d.get("usage", {}).get(k) for k in ("prompt_tokens", "completion_tokens", "total_tokens")},
        }
    except urllib.error.HTTPError as e:                          # 网关返回 4xx/5xx
        return {"ok": False, "error": f"HTTP {e.code}: {e.read().decode('utf-8', 'ignore')[:150]}", "seconds": round(time.time() - t0, 2)}  # 截断错误体避免日志过长
    except Exception as e:                                       # 超时、JSON 解析失败、KeyError 等
        return {"ok": False, "error": f"{type(e).__name__}: {e}", "seconds": round(time.time() - t0, 2)}


# ---------------- 建议质量指标 ----------------

def bigrams(t):
    # 取字符二元组集合，用于衡量两段文本的相似度（中文无需分词即可用）
    return {t[i:i + 2] for i in range(len(t) - 1)}


def jaccard(a, b):
    A, B = bigrams(a), bigrams(b)              # 两段文本的字符二元组集合
    return len(A & B) / max(1, len(A | B))     # 交集/并集；分母兜 1 防除零


def expected_missing(case):
    """用例的期望缺失关键词：JD 关键词中未出现在简历原文里的项。"""
    text = case["resume"].lower()                            # 简历原文转小写，做不区分大小写匹配
    return [k for k in case["keywords"] if k.lower() not in text]  # 未命中的关键词即「应该被指出的缺失」


def quality_metrics(run, case):
    sugg = run.get("suggestions", [])                        # 本次模型给出的建议列表
    n = max(1, len(sugg))                                    # 比例计算的分母，兜 1 防止除零
    all_text = " ".join(s.get("text", "") for s in sugg)     # 建议正文拼接，用于统计关键词提及
    struct_ok = all(s.get("module") and s.get("level") in ("high", "medium", "low") and s.get("text") for s in sugg)  # 结构是否全部合法
    count_ok = 2 <= len(sugg) <= 5                           # 条数是否落在约定的 2-5 条
    exp_missing = expected_missing(case)                     # 期望缺失关键词
    mentioned = [k for k in exp_missing if k in all_text]    # 建议中真正提到的缺失关键词
    cover = len(mentioned) / max(1, len(exp_missing))        # 提及率：命中数/期望数
    action = sum(1 for s in sugg if any(w in s.get("text", "") for w in ACTION_WORDS)) / n  # 含动作词的建议占比
    len_ok = sum(1 for s in sugg if 10 <= len(s.get("text", "")) <= 300) / n                # 长度合规（10-300 字）占比
    # 两两组合计算建议之间的相似度，用于发现「换个说法重复同一句」的低质输出
    sims = [jaccard(sugg[i]["text"], sugg[j]["text"]) for i in range(len(sugg)) for j in range(i + 1, len(sugg))]
    max_sim = max(sims) if sims else 0.0                     # 只有一条建议时无相似度，记 0
    return {
        "structOk": struct_ok, "countOk": count_ok, "suggestionCount": len(sugg),
        "expectedMissing": exp_missing, "missingMentioned": mentioned,
        "keywordCover": round(cover, 3), "actionRatio": round(action, 3),   # 保留 3 位小数便于阅读
        "lenOkRatio": round(len_ok, 3), "maxDuplicate": round(max_sim, 3),
    }


def score_of_metrics(m):
    """质量综合分（0-100）：六项指标加权，权重合计 1。"""
    parts = [                                    # (指标得分 0-1, 权重)
        (1.0 if m["structOk"] else 0.0, 0.20),   # 结构合法最重要：不合法则下游无法渲染
        (1.0 if m["countOk"] else 0.0, 0.15),    # 条数在 2-5 条内
        (m["keywordCover"], 0.25),               # 缺失关键词提及率，权重最高（体现分析是否有针对性）
        (m["actionRatio"], 0.20),                # 可执行动作词覆盖
        (m["lenOkRatio"], 0.10),                 # 长度合规
        (1.0 - m["maxDuplicate"], 0.10),         # 重复度越低得分越高
    ]
    return round(sum(v * w for v, w in parts) * 100)  # 加权和放大到百分制


# ---------------- 主流程 ----------------

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", default=",".join(DEFAULT_MODELS))  # 逗号分隔的模型列表，默认取预置 4 个
    ap.add_argument("--runs", type=int, default=3, help="一致性采样次数")  # 重复采样次数，越大统计越稳
    ap.add_argument("--list", action="store_true", help="仅列出可用模型")   # 只列模型、不跑评测
    args = ap.parse_args()

    if not KEY:                                          # 没有密钥无法调用网关
        print("缺少 AI_API_KEY 环境变量"); sys.exit(1)

    miss = check_prompt_consistency()                    # 评测口径一致性守卫
    if miss:
        print(f"[警告] 评测 prompt 与 AiClient.java 不一致的部分：{miss}，结果不能代表生产行为")
        sys.exit(2)                                      # 用 2 区分「口径不一致」与普通失败
    print("[OK] prompt 与 AiClient.java 一致")

    models = [m.strip() for m in args.models.split(",") if m.strip()]  # 拆分并去掉空项

    if args.list:                                        # --list 分支：只查模型清单
        req = urllib.request.Request(BASE + "/models")   # 网关的模型列表接口
        req.add_header("Authorization", "Bearer " + KEY)
        with urllib.request.urlopen(req, timeout=30) as r:
            d = json.loads(r.read().decode())
        for m in d["data"]:                              # 左对齐打印 id/name/credits 三列
            print(f"{m['id']:<42} {m.get('name',''):<16} {m.get('credits','')}")
        return

    # 1) 探测模型可用性（便宜的一次调用，case1）
    print("\n== 1/3 探测模型可用性 ==")
    usable = []                                          # 探测通过的模型
    probe = {}                                           # 探测明细，写入结果 JSON
    for m in models:
        r = call_model(m, CASES[0], timeout=PROBE_TIMEOUT)  # 用高匹配用例做一次轻量调用
        probe[m] = {"ok": r["ok"], "error": r.get("error", ""), "seconds": r.get("seconds")}
        print(f"  {m:<28} {'可用' if r['ok'] else '不可用: ' + r.get('error','')[:80]}"  # 打印探测结论
              + (f"（{r['seconds']}s，score={r['score']}）" if r["ok"] else ""))
        if r["ok"]:
            usable.append(m)                             # 只保留可用模型
    if not usable:
        print("没有可用模型，终止"); sys.exit(1)

    # 2) 评分一致性：生产模型（第一个可用）× case1 × N 次
    prod = usable[0]                                     # 约定第一个可用模型即生产模型
    print(f"\n== 2/3 评分一致性（{prod} × case1 × {args.runs} 次）==")
    runs = []                                            # 每次采样的结果
    for i in range(args.runs):
        r = call_model(prod, CASES[0])                   # 同模型同用例重复调用
        runs.append(r)
        if r["ok"]:
            print(f"  第{i + 1}次：score={r['score']} {r['seconds']}s")
        else:
            print(f"  第{i + 1}次：失败 {r.get('error','')[:60]}")
        time.sleep(1)                                    # 间隔 1 秒，避免触发限流
    ok_scores = [r["score"] for r in runs if r["ok"]]    # 只统计成功样本的分数
    consistency = {                                      # 一致性统计结果
        "model": prod, "case": "case1", "runs": args.runs,
        "okCount": len(ok_scores),                       # 成功样本数
        "scores": ok_scores,                             # 原始分数序列，便于复核
        "mean": round(statistics.mean(ok_scores), 1) if ok_scores else None,   # 均值
        "stdev": round(statistics.stdev(ok_scores), 2) if len(ok_scores) > 1 else 0,  # 标准差需至少 2 个样本
        "range": (max(ok_scores) - min(ok_scores)) if ok_scores else None,     # 极差
        "consistentWithin10": (max(ok_scores) - min(ok_scores)) <= 10 if ok_scores else None,  # 验收口径：极差≤10
        "avgSeconds": round(statistics.mean([r["seconds"] for r in runs if r["ok"]]), 2) if ok_scores else None,
        "failures": [r.get("error") for r in runs if not r["ok"]],             # 失败样本的错误信息
    }
    print(f"  均值 {consistency['mean']} · 标准差 {consistency['stdev']} · "
          f"极差 {consistency['range']} · 极差≤10: {consistency['consistentWithin10']}")

    # 3) 多模型对比：可用模型 × 3 用例 × 1 次
    print(f"\n== 3/3 多模型对比（{len(usable)} 模型 × {len(CASES)} 用例）==")
    comparison = []                                       # 每个模型一条汇总记录
    for m in usable:
        rows = []                                         # 该模型在各用例上的明细
        for c in CASES:
            r = call_model(m, c)                          # 单次调用
            q = quality_metrics(r, c) if r["ok"] else None  # 仅在成功时计算质量指标
            rows.append({"case": c["id"], "label": c["label"], "run": r, "quality": q})
            state = f"score={r['score']} {r['seconds']}s 质量分={score_of_metrics(q) if q else '—'}" if r["ok"] else "失败"  # 控制台一行摘要
            print(f"  {m:<28} {c['id']} {state}")
            time.sleep(1)                                 # 每次调用后稍作停顿
        ok_rows = [x for x in rows if x["run"]["ok"]]     # 该模型的成功样本
        qs = [score_of_metrics(x["quality"]) for x in ok_rows]  # 各成功样本的质量综合分
        comparison.append({
            "model": m,
            "okCount": len(ok_rows), "total": len(rows),  # 成功数/总数
            "failRate": round(1 - len(ok_rows) / len(rows), 3),   # 失败率
            "avgScore": round(statistics.mean([x["run"]["score"] for x in ok_rows]), 1) if ok_rows else None,  # 平均分
            "scoreSpread": [x["run"]["score"] for x in ok_rows],  # 各用例分数分布
            "avgSeconds": round(statistics.mean([x["run"]["seconds"] for x in ok_rows]), 2) if ok_rows else None,  # 平均耗时
            # 部分网关不返回 usage，缺失时按 0 计入平均，避免整段统计崩掉
            "avgTokens": round(statistics.mean([x["run"].get("usage", {}).get("total_tokens") or 0 for x in ok_rows])) if ok_rows else None,
            "avgQuality": round(statistics.mean(qs), 1) if qs else None,   # 平均质量分
            "missingHit": round(statistics.mean([x["quality"]["keywordCover"] for x in ok_rows]), 3) if ok_rows else None,  # 平均关键词提及率
            "cases": [{"case": x["case"], "score": x["run"].get("score"), "quality": x["quality"],
                       "suggestions": x["run"].get("suggestions")} for x in rows],  # 保留原始建议，便于人工抽查
        })
        print(f"  -> {m}: 均分 {comparison[-1]['avgScore']} · 平均耗时 {comparison[-1]['avgSeconds']}s · "
              f"质量分 {comparison[-1]['avgQuality']} · 失败率 {comparison[-1]['failRate']}")

    # 输出 JSON
    RESULT_DIR.mkdir(parents=True, exist_ok=True)         # 目录不存在则创建，已存在不报错
    ts = datetime.now().strftime("%Y%m%d-%H%M%S")         # 时间戳，保证多次评测结果不互相覆盖
    result = {                                            # 落盘的完整结果结构
        "timestamp": datetime.now().isoformat(), "endpoint": BASE,   # 评测时间与被测网关（不含密钥）
        "promptConsistent": not miss, "probe": probe,                # 口径一致性与探测明细
        "consistency": consistency, "comparison": comparison,        # 一致性与多模型对比
        "cases": [{k: v for k, v in c.items()} for c in CASES],      # 复制一份用例，便于结果自解释
        "metricDefinition": {                                        # 指标口径说明，写进报告可直接引用
            "structOk": "suggestions 每条含 module/level/text 且 level 合法",
            "countOk": "建议条数 2~5",
            "keywordCover": "建议文本中提到的「期望缺失关键词」比例（期望缺失 = JD 关键词中未出现在简历原文的项）",
            "actionRatio": "含可执行动作词的建议比例",
            "maxDuplicate": "建议两两字符二元组 Jaccard 相似度最大值（越低越好）",
            "lenOkRatio": "建议长度 10~300 字的比例",
            "qualityScore": "以上六项加权（0.20/0.15/0.25/0.20/0.10/0.10）×100",
        },
    }
    out_json = RESULT_DIR / f"model_eval_{ts}.json"                        # 结果文件路径
    out_json.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")  # 中文不转义，缩进 2 便于阅读
    print(f"\n[OK] 原始数据已写入 {out_json}")


if __name__ == "__main__":
    main()
