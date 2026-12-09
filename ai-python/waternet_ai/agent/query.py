"""管段台账的通用查询条件。

把「大于 / 不小于 / 小于 / 不大于 / 之间 / 精确值」统一收敛成闭区间
（min/max），下游只按非空字段拼 SQL，不再为每种问法单独写分支。

字段有两个来源：
1. `extractor.extract_pipe_query()`：DeepSeek 只做「问题 → 字段」的翻译；
2. `PipeQuery.from_slots()`：未配置模型或调用失败时的本地规则兜底。
"""

from __future__ import annotations

from dataclasses import dataclass

MATERIALS = ("灰口铸铁", "球墨铸铁", "钢管", "PE")
SORTS = {
    "age_desc": "管龄最大",
    "age_asc": "管龄最小",
    "diameter_desc": "管径最大",
    "diameter_asc": "管径最小",
}
_AGE_LIMIT = (0, 200)
_DIAMETER_LIMIT = (10, 5000)


def range_from_op(value: int, op: str | None) -> tuple[int | None, int | None]:
    """把比较运算符换算成闭区间；未知运算符按精确匹配处理。"""
    if op == "gt":
        return value + 1, None
    if op == "ge":
        return value, None
    if op == "lt":
        return None, value - 1
    if op == "le":
        return None, value
    return value, value


@dataclass(slots=True)
class PipeQuery:
    road: str | None = None
    material: str | None = None
    age_min: int | None = None
    age_max: int | None = None
    diameter_min: int | None = None
    diameter_max: int | None = None
    # 仅用于展示的原始比较语义（如“大于 500”），让回复文案与用户问法一致；
    # 查询仍只下发上面的闭区间，不参与 SQL。
    age_op: str | None = None
    age_value: int | None = None
    diameter_op: str | None = None
    diameter_value: int | None = None
    # 极值/排序：age_desc、age_asc、diameter_desc、diameter_asc（白名单校验）
    sort: str | None = None

    def is_empty(self) -> bool:
        return not (
            self.road
            or self.material
            or self.age_min is not None
            or self.age_max is not None
            or self.diameter_min is not None
            or self.diameter_max is not None
            or self.sort
        )

    def normalized(self) -> "PipeQuery":
        """清洗字段：去空白、限定管材取值、区间上下界互换并裁剪到合理范围。"""
        road = (self.road or "").strip()[:20] or None
        material = (self.material or "").strip() or None
        if material:
            upper = material.upper()
            material = "PE" if upper == "PE" else next(
                (item for item in MATERIALS if item in material), None
            )

        age_min, age_max = _clamp(self.age_min, self.age_max, _AGE_LIMIT)
        diameter_min, diameter_max = _clamp(
            self.diameter_min, self.diameter_max, _DIAMETER_LIMIT
        )
        age_op, age_value = self.age_op, self.age_value
        if age_value is None or (age_min is None and age_max is None):
            age_op, age_value = None, None
        diameter_op, diameter_value = self.diameter_op, self.diameter_value
        if diameter_value is None or (diameter_min is None and diameter_max is None):
            diameter_op, diameter_value = None, None
        sort = (self.sort or "").strip().lower() or None
        sort = sort if sort in SORTS else None
        return PipeQuery(
            road=road,
            material=material,
            age_min=age_min,
            age_max=age_max,
            diameter_min=diameter_min,
            diameter_max=diameter_max,
            age_op=age_op,
            age_value=age_value,
            diameter_op=diameter_op,
            diameter_value=diameter_value,
            sort=sort,
        )

    def to_params(self) -> dict:
        return {
            "road": self.road,
            "material": self.material,
            "age_min": self.age_min,
            "age_max": self.age_max,
            "diameter_min": self.diameter_min,
            "diameter_max": self.diameter_max,
            "sort": self.sort,
        }

    def describe(self) -> str:
        parts: list[str] = []
        if self.sort:
            parts.append(SORTS[self.sort])
        if self.road:
            parts.append(f"{self.road}上")
        if self.material:
            parts.append(f"材质为{self.material}")
        parts.append(
            describe_filter(
                "管龄", self.age_min, self.age_max, "年", "",
                self.age_op, self.age_value,
            )
        )
        parts.append(
            describe_filter(
                "管径", self.diameter_min, self.diameter_max, "", "DN",
                self.diameter_op, self.diameter_value,
            )
        )
        return "、".join(item for item in parts if item) or "符合条件"

    @classmethod
    def from_slots(cls, slots) -> "PipeQuery":
        """本地规则兜底：把路由槽位换算成同一套区间字段。"""
        age_min, age_max = (
            range_from_op(slots.age, slots.age_op)
            if slots.age is not None
            else (None, None)
        )
        if slots.diameter is None:
            diameter_min, diameter_max = None, None
        elif slots.diameter_max is not None:
            diameter_min, diameter_max = slots.diameter, slots.diameter_max
        else:
            diameter_min, diameter_max = range_from_op(
                slots.diameter, slots.diameter_op
            )
        is_range = diameter_min is not None and diameter_max is not None
        return cls(
            road=slots.road,
            material=slots.material,
            age_min=age_min,
            age_max=age_max,
            diameter_min=diameter_min,
            diameter_max=diameter_max,
            age_op=slots.age_op if slots.age is not None else None,
            age_value=slots.age,
            diameter_op=None if is_range else slots.diameter_op,
            diameter_value=None if is_range else slots.diameter,
            sort=getattr(slots, "sort", None),
        ).normalized()


def _clamp(
    low: int | None, high: int | None, limits: tuple[int, int]
) -> tuple[int | None, int | None]:
    floor, ceil = limits
    if low is not None and high is not None and low > high:
        low, high = high, low
    if low is not None:
        low = max(floor, min(low, ceil))
    if high is not None:
        high = max(floor, min(high, ceil))
    if low is not None and high is not None and low > high:
        return None, None
    return low, high


def describe_range(
    label: str, low: int | None, high: int | None, suffix: str, prefix: str = ""
) -> str:
    if low is None and high is None:
        return ""
    if low is not None and high is not None:
        if low == high:
            return f"{label}为{prefix}{low}{suffix}"
        return f"{label}在{prefix}{low}{suffix}到{prefix}{high}{suffix}之间"
    if low is not None:
        return f"{label}不小于{prefix}{low}{suffix}"
    return f"{label}不大于{prefix}{high}{suffix}"


_OP_WORDS = {
    "gt": "大于",
    "ge": "不小于",
    "lt": "小于",
    "le": "不大于",
    "eq": "为",
}


def describe_filter(
    label: str,
    low: int | None,
    high: int | None,
    suffix: str,
    prefix: str = "",
    op: str | None = None,
    value: int | None = None,
) -> str:
    """优先按原始比较语义描述（“大于 DN500”），缺失时退回闭区间描述。"""
    word = _OP_WORDS.get((op or "").lower())
    if word and value is not None:
        return f"{label}{word}{prefix}{value}{suffix}"
    return describe_range(label, low, high, suffix, prefix)