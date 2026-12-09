"""Pipe-level annual burst screening with an explicit, auditable data contract.

The supplied 2024 events were generated from ACCID. This program detects that
provenance and deliberately excludes ACCID and all other post-event fields.
Its 2024 holdout is an internal demonstration, never a 2025 accuracy claim.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
from datetime import datetime
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
from sklearn.compose import ColumnTransformer
from sklearn.impute import SimpleImputer
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import average_precision_score, roc_auc_score
from sklearn.model_selection import train_test_split
from sklearn.pipeline import Pipeline
from sklearn.preprocessing import OneHotEncoder, StandardScaler

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_PIPES = ROOT / "data" / "DemoPipes属性数据.xlsx"
DEFAULT_EVENTS = ROOT / "data" / "历史爆管记录_2024.xlsx"
OUTPUT = ROOT / "local-runtime" / "burst-forecast"
MODEL_VERSION = "a05-2024-static-pipe-v1"
NUMERIC = ["GJ", "PIPEAGE", "BURDEP", "GWLEV"]
CATEGORICAL = ["CZ", "INSTYPE", "JOINTT", "GEO", "RDTYPE", "TRAF", "BLDENS", "FAC", "LMX"]
FEATURES = NUMERIC + CATEGORICAL
# Explicitly forbidden: the source event list is derived from ACCID, and
# repair/inspection/score/hydraulic snapshots may have been recorded afterwards.
FORBIDDEN = {"ACCID", "RISK", "REPCNT", "REPCO2", "LSTINSP", "RENYR", "PRESS", "FLOW", "VELOC"}
assert not set(FEATURES) & FORBIDDEN


def read_table(path: Path, sheet: str | int = 0) -> pd.DataFrame:
    if path.suffix.lower() in {".xlsx", ".xlsm"}:
        return pd.read_excel(path, sheet_name=sheet)
    if path.suffix.lower() == ".csv":
        return pd.read_csv(path, dtype={"ID": str, "BH": str}, encoding="utf-8-sig")
    raise ValueError("Only .xlsx/.xlsm/.csv input is supported")


def canonical_pipes(path: Path, year: int | None = None) -> pd.DataFrame:
    if path.suffix.lower() in {".xlsx", ".xlsm"}:
        with pd.ExcelFile(path) as workbook:
            dated = [name for name in workbook.sheet_names
                     if year is not None and str(year) in name and
                     ("属性" in name or "pipe" in name.lower())]
            sheet = dated[0] if dated else "全部属性" if "全部属性" in workbook.sheet_names else 0
        frame = read_table(path, sheet)
    else:
        frame = read_table(path)
    frame.columns = [re.search(r"\(([A-Z][A-Z0-9]*)\)\s*$", str(c)).group(1)
                     if re.search(r"\(([A-Z][A-Z0-9]*)\)\s*$", str(c)) else str(c).strip()
                     for c in frame.columns]
    missing = set(["ID", "BH", *FEATURES]) - set(frame.columns)
    if missing:
        raise ValueError(f"Missing pipe columns: {sorted(missing)}")
    if frame["ID"].isna().any():
        raise ValueError("Pipe ID cannot be empty")
    frame["ID"] = frame["ID"].astype(str).str.replace(r"\.0$", "", regex=True).str.strip()
    if frame["ID"].duplicated().any():
        raise ValueError("Pipe ID must be unique")
    frame["BH"] = frame["BH"].fillna("").astype(str)
    if frame.empty:
        raise ValueError("Pipe attribute table is empty")
    for key in NUMERIC:
        frame[key] = pd.to_numeric(frame[key], errors="coerce")
    for key in CATEGORICAL:
        frame[key] = frame[key].astype("string").fillna("未知").astype(str)
    return frame


def event_table(path: Path, year: int) -> pd.DataFrame:
    if path.suffix.lower() in {".xlsx", ".xlsm"}:
        with pd.ExcelFile(path) as workbook:
            dated = [name for name in workbook.sheet_names
                     if str(year) in name and ("爆管" in name or "burst" in name.lower())]
        return read_table(path, dated[0] if dated else 0)
    return read_table(path)


def event_counts(path: Path, year: int) -> pd.Series:
    events = event_table(path, year)
    key = "管道ID" if "管道ID" in events.columns else "ID" if "ID" in events.columns else None
    if key is None:
        raise ValueError("Actual-event table needs 管道ID or ID")
    if events[key].isna().any():
        raise ValueError("Actual-event pipe ID cannot be empty")
    ids = events[key].astype(str).str.replace(r"\.0$", "", regex=True).str.strip()
    return ids.value_counts()


def features(frame: pd.DataFrame) -> pd.DataFrame:
    # Only this allowlist is passed to sklearn; IDs, labels and future fields
    # cannot leak into preprocessing via a forgotten drop().
    return frame[FEATURES]


def estimator() -> Pipeline:
    pre = ColumnTransformer([
        ("numeric", Pipeline([("impute", SimpleImputer(strategy="median")),
                               ("scale", StandardScaler())]), NUMERIC),
        ("category", Pipeline([("impute", SimpleImputer(strategy="most_frequent")),
                                ("encode", OneHotEncoder(handle_unknown="ignore"))]), CATEGORICAL),
    ])
    return Pipeline([("preprocess", pre),
                     ("classifier", LogisticRegression(max_iter=1500, class_weight="balanced", random_state=20260927))])


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def load_frozen_model(path: Path) -> dict:
    manifest_path = path.parent / "model-manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if manifest.get("modelSha256") != sha256(path):
        raise ValueError("Model hash differs from frozen pre-2025 manifest")
    if manifest.get("2025LabelsUsed") is not False:
        raise ValueError("Model manifest does not certify 2024-only training")
    bundle = joblib.load(path)
    if bundle.get("features") != FEATURES or bundle.get("model_version") != MODEL_VERSION:
        raise ValueError("Model schema/version mismatch")
    return bundle


def metrics(y: np.ndarray, score: np.ndarray) -> dict:
    result = {"pipes": int(len(y)), "burstPipes": int(y.sum()),
              "prevalence": round(float(y.mean()), 6)}
    if len(np.unique(y)) < 2:
        result.update({"rocAuc": None, "averagePrecision": None})
    else:
        result.update({"rocAuc": round(float(roc_auc_score(y, score)), 6),
                       "averagePrecision": round(float(average_precision_score(y, score)), 6)})
    order = np.argsort(-score, kind="stable")
    for frac in (0.05, 0.10):
        k = max(1, int(np.ceil(len(y) * frac)))
        found = int(y[order[:k]].sum())
        result[f"top{int(frac * 100)}Percent"] = {
            "inspectedPipes": k, "foundBurstPipes": found,
            "precision": round(found / k, 6),
            "recall": round(found / int(y.sum()), 6) if y.sum() else None,
        }
    return result


def write_ranked(frame: pd.DataFrame, score: np.ndarray, out: Path, year: int,
                 burst_fraction: float, assumption: str | None = None) -> None:
    ranked = pd.DataFrame({"pipe_id": frame["ID"].to_numpy(),
                           "pipe_no": frame["BH"].to_numpy(),
                           "model_score_not_calibrated_probability": score})
    ranked = ranked.sort_values("model_score_not_calibrated_probability", ascending=False,
                                kind="stable").reset_index(drop=True)
    ranked.insert(0, "year", year)
    ranked.insert(1, "rank", np.arange(1, len(ranked) + 1))
    # The hard decision is fixed from 2024 burst-pipe prevalence before any
    # private 2025 labels are revealed. It is a screening rule, not a probability cutoff.
    predicted_count = max(1, int(np.ceil(len(ranked) * burst_fraction)))
    ranked["predicted_burst"] = ranked["rank"] <= predicted_count
    ranked["model_version"] = MODEL_VERSION
    ranked["top_10_percent_inspection"] = ranked["rank"] <= int(np.ceil(len(ranked) * .10))
    if assumption is not None:
        ranked["input_assumption"] = assumption
    out.parent.mkdir(parents=True, exist_ok=True)
    ranked.to_csv(out, index=False, encoding="utf-8-sig")
    selected = out.with_name(out.stem + "-predicted-burst-pipes.csv")
    ranked.loc[ranked["predicted_burst"]].to_csv(selected, index=False, encoding="utf-8-sig")


def train(args: argparse.Namespace) -> None:
    frame = canonical_pipes(args.pipes, 2024)
    counts = event_counts(args.events, 2024)
    unknown = sorted(set(counts.index) - set(frame["ID"]))
    if unknown:
        raise ValueError(f"Event IDs missing in pipe table: {unknown[:10]}")
    y = frame["ID"].map(counts).fillna(0).gt(0).astype(int).to_numpy()
    # Detect and disclose that the provided event list is a re-expression of
    # the same ACCID field, so a random holdout cannot prove future skill.
    derived_from_accid = ("ACCID" in frame and
                          np.array_equal(frame["ID"].map(counts).fillna(0).to_numpy(),
                                         pd.to_numeric(frame["ACCID"], errors="coerce").fillna(0).to_numpy()))
    idx_train, idx_test = train_test_split(np.arange(len(y)), test_size=.20,
                                            random_state=20260927, stratify=y)
    holdout_model = estimator().fit(features(frame.iloc[idx_train]), y[idx_train])
    holdout_score = holdout_model.predict_proba(features(frame.iloc[idx_test]))[:, 1]
    full_model = estimator().fit(features(frame), y)
    args.output.mkdir(parents=True, exist_ok=True)
    burst_fraction = float(y.mean())
    model_path = args.output / "burst-model-2024.joblib"
    joblib.dump({"model": full_model, "features": FEATURES, "trained_year": 2024,
                 "model_version": MODEL_VERSION, "selection_fraction": burst_fraction,
                 "training_burst_pipes": int(y.sum()), "training_pipe_count": len(y),
                 "data_provenance": "events reproduce ACCID" if derived_from_accid else "independent event provenance unverified"},
                model_path)
    manifest = {"modelVersion": MODEL_VERSION,
                "frozenAt": datetime.now().astimezone().isoformat(timespec="seconds"),
                "sourcePipesSha256": sha256(args.pipes),
                "sourceEventsSha256": sha256(args.events),
                "modelSha256": sha256(model_path),
                "predictScriptSha256": sha256(Path(__file__)),
                "2025LabelsUsed": False,
                "decisionFraction": burst_fraction}
    (args.output / "model-manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    holdout_k = max(1, int(np.ceil(len(idx_test) * burst_fraction)))
    holdout_order = np.argsort(-holdout_score, kind="stable")
    holdout_hits = int(y[idx_test][holdout_order[:holdout_k]].sum())
    report = {"sourcePipeRows": len(frame), "sourceEventRows": int(counts.sum()),
              "sourceBurstPipes": int(y.sum()), "eventsExactlyReproduceACCID": bool(derived_from_accid),
              "modelVersion": MODEL_VERSION,
              "fixedDecisionRule": {"basis": "top fraction equal to 2024 burst-pipe prevalence",
                                    "fraction": round(burst_fraction, 6),
                                    "trainingBurstPipes": int(y.sum()), "trainingPipes": len(y)},
              "excludedPostEventFields": sorted(FORBIDDEN), "inputFeatures": FEATURES,
              "holdout": metrics(y[idx_test], holdout_score),
              "holdoutAtFixedDecisionRule": {"predictedBurstPipes": holdout_k,
                                             "correctBurstPipes": holdout_hits,
                                             "precision": round(holdout_hits / holdout_k, 6),
                                             "recall": round(holdout_hits / int(y[idx_test].sum()), 6)},
              "holdoutInterpretation": "Internal random split of 2024 labels; not independent 2025 validation. Supplied example events exactly reproduce ACCID." if derived_from_accid else "Internal random split of 2024 labels; not independent 2025 validation.",
              "modelScoreInterpretation": "Ranking score only; balanced training makes it unsuitable as calibrated burst probability.",
              "2025Status": "No 2025 pipe attributes or independently observed burst labels supplied."}
    (args.output / "validation-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    review = pd.DataFrame({"pipe_id": frame.iloc[idx_test]["ID"].to_numpy(),
                           "pipe_no": frame.iloc[idx_test]["BH"].to_numpy(),
                           "model_score_not_calibrated_probability": holdout_score,
                           "actual_2024_burst": y[idx_test]})
    review = review.sort_values("model_score_not_calibrated_probability", ascending=False,
                                kind="stable").reset_index(drop=True)
    review.insert(0, "rank", np.arange(1, len(review) + 1))
    review["top_10_percent_inspection"] = review["rank"] <= int(np.ceil(len(review) * .10))
    review.to_csv(args.output / "2024-holdout-pipe-review.csv", index=False, encoding="utf-8-sig")
    template = pd.DataFrame(columns=["ID", "BH", *FEATURES])
    template.to_csv(args.output / "2025-pipe-input-template.csv", index=False, encoding="utf-8-sig")
    pd.DataFrame(columns=["管道ID", "爆管日期"]).to_csv(args.output / "2025-actual-events-template.csv", index=False, encoding="utf-8-sig")
    print(json.dumps(report, ensure_ascii=False, indent=2))


def predict(args: argparse.Namespace) -> None:
    bundle = load_frozen_model(args.model)
    frame = canonical_pipes(args.pipes, args.year)
    score = bundle["model"].predict_proba(features(frame))[:, 1]
    write_ranked(frame, score, args.out, args.year, float(bundle["selection_fraction"]))
    print(f"Ranked {len(frame)} pipes into {args.out}; explicit predicted-burst list saved beside it")


def carry_forward(args: argparse.Namespace) -> None:
    """Freeze a pre-2025 forecast when only 2024 static attributes exist."""
    bundle = load_frozen_model(args.model)
    frame = canonical_pipes(args.pipes, 2024)
    frame["PIPEAGE"] = frame["PIPEAGE"] + 1
    score = bundle["model"].predict_proba(features(frame))[:, 1]
    write_ranked(frame, score, args.out, 2025, float(bundle["selection_fraction"]),
                 "2024 static attributes carried forward; PIPEAGE +1; pipe changes unknown")
    print(f"Wrote {len(frame)} provisional 2025 pipe rankings to {args.out}; replace with actual 2025 attributes when supplied")


def evaluate(args: argparse.Namespace) -> None:
    predicted = pd.read_csv(args.predictions, dtype={"pipe_id": str})
    years = predicted["year"].dropna().unique()
    if len(years) != 1:
        raise ValueError("Prediction file must contain exactly one year")
    actual = event_table(args.events, int(years[0]))
    if "爆管日期" in actual.columns and not actual.empty:
        dates = pd.to_datetime(actual["爆管日期"], errors="coerce")
        if dates.isna().any() or (dates.dt.year != int(years[0])).any():
            raise ValueError("Actual event dates must match prediction year")
    if predicted["pipe_id"].duplicated().any():
        raise ValueError("Prediction pipe IDs must be unique")
    counts = event_counts(args.events, int(years[0]))
    unknown = sorted(set(counts.index) - set(predicted["pipe_id"]))
    if unknown:
        raise ValueError(f"Actual burst IDs absent from prediction: {unknown[:10]}")
    y = predicted["pipe_id"].isin(counts.index).to_numpy(dtype=int)
    score = predicted["model_score_not_calibrated_probability"].to_numpy(dtype=float)
    result = metrics(y, score)
    if "predicted_burst" not in predicted.columns:
        raise ValueError("Prediction file lacks predicted_burst; regenerate with the frozen model")
    selected = predicted["predicted_burst"].astype(str).str.lower().eq("true").to_numpy()
    tp = int(np.sum(selected & (y == 1)))
    fp = int(np.sum(selected & (y == 0)))
    fn = int(np.sum(~selected & (y == 1)))
    result["specificPipePrediction"] = {
        "predictedBurstPipes": int(selected.sum()), "correctPipeIds": tp,
        "falsePositives": fp, "missedBurstPipes": fn,
        "precision": round(tp / (tp + fp), 6) if tp + fp else None,
        "recall": round(tp / (tp + fn), 6) if tp + fn else None,
        "f1": round(2 * tp / (2 * tp + fp + fn), 6) if 2 * tp + fp + fn else None,
    }
    result["actualEventRows"] = int(counts.sum())
    result["predictionFile"] = str(args.predictions)
    result["actualFile"] = str(args.events)
    comparison = predicted.copy()
    comparison["actual_burst"] = y.astype(bool)
    comparison["comparison"] = np.select(
        [selected & (y == 1), selected & (y == 0), ~selected & (y == 1)],
        ["correct_predicted_burst", "false_alarm", "missed_burst"],
        default="correct_non_burst",
    )
    comparison_path = args.out.with_suffix(".csv")
    result["comparisonFile"] = str(comparison_path)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    comparison.to_csv(comparison_path, index=False, encoding="utf-8-sig")
    print(json.dumps(result, ensure_ascii=False, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("train")
    p.add_argument("--pipes", type=Path, default=DEFAULT_PIPES)
    p.add_argument("--events", type=Path, default=DEFAULT_EVENTS)
    p.add_argument("--output", type=Path, default=OUTPUT)
    p.set_defaults(run=train)
    p = commands.add_parser("predict")
    p.add_argument("--model", type=Path, default=OUTPUT / "burst-model-2024.joblib")
    p.add_argument("--pipes", type=Path, required=True)
    p.add_argument("--year", type=int, default=2025)
    p.add_argument("--out", type=Path, default=OUTPUT / "2025-predictions.csv")
    p.set_defaults(run=predict)
    p = commands.add_parser("carry-forward")
    p.add_argument("--model", type=Path, default=OUTPUT / "burst-model-2024.joblib")
    p.add_argument("--pipes", type=Path, default=DEFAULT_PIPES)
    p.add_argument("--out", type=Path, default=OUTPUT / "2025-carry-forward-forecast.csv")
    p.set_defaults(run=carry_forward)
    p = commands.add_parser("evaluate")
    p.add_argument("--predictions", type=Path, default=OUTPUT / "2025-predictions.csv")
    p.add_argument("--events", type=Path, required=True)
    p.add_argument("--out", type=Path, default=OUTPUT / "2025-evaluation.json")
    p.set_defaults(run=evaluate)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
