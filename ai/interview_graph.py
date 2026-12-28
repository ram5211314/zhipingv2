"""Offline interview transitions. Recruitment owns the state between calls."""

from dataclasses import dataclass
from functools import lru_cache
import re
from typing import TypedDict

from service import skill_forms, skill_pattern


class Exchange(TypedDict):
    index: int
    followup: bool
    prompt: str
    answer: str
    feedback: str


class Report(TypedDict):
    summary: str
    strengths: list[str]
    suggestions: list[str]


class Interview(TypedDict):
    title: str
    plan: list[str]
    index: int
    followup: bool
    next: str
    complete: bool
    history: list[Exchange]
    report: Report | None


@dataclass(frozen=True)
class Check:
    pattern: str
    strength: str
    suggestion: str
    question: str
    options: bool = False


DETAIL = r"([^，,。；;！!？?\n]{3,64})"
OPTION = r"([^，,。；;！!？?\n]{2,32})"
FILLER = re.compile(r"(?:这个|那个|一个|一下|进行|相关|本人|负责|项目|任务|工作|方案|实现|优化|提升|降低|"
                    r"对比|结果|数字|指标|原因|数据|统计|选择|方法|处理|措施|目标|情况|事情|解决|验证|其他|"
                    r"不清楚|不知道|没想过|未决定|(?:什么|多少|若干)|(?:了|的|和|与|比|是|就|在|很|等))")

TOPICS = (
    ("经历与分工", (
        Check(
            rf"(?:在{DETAIL}(?:项目|实习|练习|课程|活动|场景|系统)(?:中|里|时|期间)|"
            rf"(?:当时|起初|原先|原本|任务是|项目中|实习期间|场景是|问题是){DETAIL})",
            "交代了接手的任务或场景。",
            "先用一句话交代当时的场景和具体任务。",
            "当时具体遇到了什么问题？请补充使用场景或任务目标。",
        ),
        Check(
            rf"(?:我(?:主要|独立|亲自|具体|先|又|随后)?|本人)(?:负责|实现|编写|设计|修改|增加|加了|"
            rf"排查|搭建|整理|完成|制作|重写|给|把|用|将|通过){DETAIL}",
            "描述了自己负责的动作或交付。",
            "说明你亲自做了哪一步，写出具体改动或交付。",
            "你自己实际做了哪一步？请说出改动的对象，以及你怎么做。",
        ),
    )),
    ("方案取舍", (
        Check(
            rf"(?:比较|对比|考虑|备选(?:方案)?(?:有|是)?){OPTION}(?:和|与|、|或){OPTION}"
            rf"|(?:选择|采用|使用|用){OPTION}[，,]?(?:而不是|而非|没有采用|替代){OPTION}",
            "指出了比较过的方案或备选做法。",
            "写出最终采用的做法和一个具体备选。",
            "你还考虑过哪一种具体做法？它和最后选的做法有什么不同？",
            options=True,
        ),
        Check(
            rf"(?:因为|考虑到|受限于|限制是|为了|代价是|成本是|缺点是|风险是|优点是|权衡了){DETAIL}",
            "给出了选择方案时考虑的条件。",
            "补充一个影响选择的约束、风险或成本。",
            "哪一个具体约束让你选了这个做法？请说明它如何影响取舍。",
        ),
    )),
    ("验证与复盘", (
        Check(
            rf"(?:测试|测量|抽查|复现|记录|统计|检查|核对|比较|对比|观察|回放|抽样|走查|复核){DETAIL}",
            "描述了可继续核对的验证动作。",
            "说清用什么数据或样本，如何验证结果。",
            "你会用哪组数据或样本、通过什么步骤验证？",
        ),
        Check(
            rf"(?:结果(?:是|显示)?|发现|观察到|实测|测出|上线后|复测后|预计|预期){DETAIL}"
            rf"|([^，,。；;！!？?\n]{{3,32}}(?:从|由)\s*\d+(?:\.\d+)?[^，,。；;！!？?\n]{{1,22}}(?:到|至)\s*\d+(?:\.\d+)?)",
            "给出了观察到的结果或预期变化。",
            "写出观察到的变化，并说明前后使用的口径。",
            "你具体观察到了什么变化？可以补充一个可核对的现象或前后对比。",
        ),
    )),
)


class Turn(TypedDict):
    job: dict[str, str]
    resume: str
    state: Interview | None
    answer: str


class InterviewContext(TypedDict):
    title: str
    focus: tuple[str, str, str]
    experience_cue: str
    state: Interview | None
    answer: str


class GraphState(TypedDict, total=False):
    request: InterviewContext
    result: Interview
    missing: list[Check]


def public_label(value: str, limit: int) -> str:
    label = " ".join(value.split())
    return label if len(label) <= limit else label[:limit - 1] + "…"


def prepare_context(turn: Turn) -> InterviewContext:
    job, resume = turn["job"], turn["resume"]
    skills = list(dict.fromkeys(part.strip() for part in re.split(r"[,，、/；;\n]+", job["skills"]) if part.strip()))
    # Only public job labels enter the generated text. The snapshot is searched, never quoted.
    overlap = next((skill for skill in skills if skill_pattern(skill_forms(skill)).search(resume)), "")
    first = overlap or (skills[0] if skills else "岗位核心能力")
    second = next((skill for skill in skills if skill != first), first)
    requirements = [item for item in re.split(r"[，,。；;！!？?\n]+", job["requirements"]) if item.strip()]
    third = next((item for item in requirements if re.search(r"稳定|性能|指标|质量|验证|测试|交付|优化", item)),
                 requirements[0] if requirements else first)
    if overlap:
        cue = "投递简历中提到了这个技能。"
    elif resume.strip():
        cue = "可以选投递简历中最接近的经历。"
    else:
        cue = "可以使用练习或假设案例，请说明案例来源。"
    return {"title": job["title"], "focus": (public_label(first, 24), public_label(second, 24), public_label(third, 30)),
            "experience_cue": cue, "state": turn["state"], "answer": turn["answer"]}


def prompt(turn: InterviewContext, index: int) -> str:
    first, second, third = turn["focus"]
    if index == 1:
        role = public_label(turn["title"], 80)
        cue = turn["experience_cue"]
        return f"应聘「{role}」时，你会用哪段与「{first}」相关的经历说明自己的贡献？{cue}请交代任务和你亲自做的一步。"
    if index == 2:
        return f"沿用之前的案例或换一个案例，围绕「{second}」说明一次方案取舍。你比较过哪些做法？哪条限制影响了选择？"
    return f"结合你的案例和岗位要求「{third}」，你会如何检查交付结果？请说明验证步骤和实际或预期的变化。"


def plan(state: GraphState) -> GraphState:
    turn = state["request"]
    return {"result": {"title": turn["title"],
                       "plan": [f"{topic} · {focus}" for (topic, _), focus in zip(TOPICS, turn["focus"])],
                       "index": 1, "followup": False, "next": prompt(turn, 1),
                       "complete": False, "history": [], "report": None}}


def has_evidence(check: Check, answers: list[str]) -> bool:
    for answer in answers:
        for match in re.finditer(check.pattern, answer):
            # Cue words and numeric strings have no weight without a described object or observation.
            fragments = [FILLER.sub("", group).strip() for group in match.groups() if group]
            if check.options:
                # An explicit comparison can name two technologies instead of describing them in Chinese.
                labels = [re.search(r"[A-Za-z][A-Za-z0-9_.+#-]+|[\u3400-\u9fff]{2,}", part) for part in fragments]
                if all(labels) and labels[0][0].casefold() != labels[1][0].casefold():
                    return True
            elif len(set(re.findall(r"[\u3400-\u9fff]", "".join(fragments)))) >= 3:
                return True
    return False


def assess(state: GraphState) -> GraphState:
    turn = state["request"]
    previous = turn["state"]
    assert previous is not None
    index = previous["index"]
    topic, checks = TOPICS[index - 1]
    answers = [item["answer"] for item in previous["history"] if item["index"] == index] + [turn["answer"]]
    missing = [check for check in checks if not has_evidence(check, answers)]
    feedback = "".join(check.suggestion for check in missing) if missing else "".join(check.strength for check in checks)
    exchange: Exchange = {"index": index, "followup": previous["followup"], "prompt": previous["next"],
                          "answer": turn["answer"], "feedback": f"{topic}。{feedback}"}
    return {"result": {**previous, "history": [*previous["history"], exchange]}, "missing": missing}


def route_answer(state: GraphState) -> str:
    result = state["result"]
    if state["missing"] and not result["followup"]:
        return "follow_up"
    return "report" if result["index"] == len(TOPICS) else "advance"


def follow_up(state: GraphState) -> GraphState:
    return {"result": {**state["result"], "followup": True, "next": state["missing"][0].question}}


def advance(state: GraphState) -> GraphState:
    index = state["result"]["index"] + 1
    return {"result": {**state["result"], "index": index, "followup": False, "next": prompt(state["request"], index)}}


def report(state: GraphState) -> GraphState:
    result = state["result"]
    strengths = []
    suggestions = []
    for index, (topic, checks) in enumerate(TOPICS, start=1):
        answers = [item["answer"] for item in result["history"] if item["index"] == index]
        present = [has_evidence(check, answers) for check in checks]
        confirmed = "".join(check.strength for check, found in zip(checks, present) if found)
        missing = "".join(check.suggestion for check, found in zip(checks, present) if not found)
        if confirmed:
            strengths.append(f"{topic}。{confirmed}")
        if missing:
            suggestions.append(f"{topic}。{missing}")
    summary = "已完成三道主问题。这份复盘依据你的回答给出练习反馈。"
    return {"result": {**result, "followup": False, "next": "", "complete": True,
                       "report": {"summary": summary, "strengths": strengths, "suggestions": suggestions}}}


@lru_cache(maxsize=1)
def compiled_graph():
    from langgraph.graph import END, START, StateGraph

    builder = StateGraph(GraphState)
    for node in (plan, assess, follow_up, advance, report):
        builder.add_node(node.__name__, node)
    builder.add_conditional_edges(START, lambda state: "plan" if state["request"]["state"] is None else "assess",
                                  {"plan": "plan", "assess": "assess"})
    builder.add_conditional_edges("assess", route_answer,
                                  {"follow_up": "follow_up", "advance": "advance", "report": "report"})
    for node in ("plan", "follow_up", "advance", "report"):
        builder.add_edge(node, END)
    return builder.compile()


def step(turn: Turn) -> Interview:
    from langsmith import tracing_context

    with tracing_context(enabled=False):
        return compiled_graph().invoke({"request": prepare_context(turn)})["result"]
