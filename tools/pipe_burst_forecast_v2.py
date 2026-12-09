"""Frozen 2024-only CatBoost rank blend for next-year specific pipe IDs.

This optional successor to pipe_burst_forecast.py uses two small CatBoost
models trained only from the supplied 2024 labels. It cannot establish true
2025 predictive accuracy before independent 2025 labels are revealed.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from datetime import datetime
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
from scipy.stats import rankdata

ROOT = Path(__file__).resolve().parents[1]
LOCAL_DEPS = ROOT / "local-runtime" / "model-deps"
sys.path.insert(0, str(ROOT))
if LOCAL_DEPS.is_dir():
    sys.path.insert(0, str(LOCAL_DEPS))
from catboost import CatBoostClassifier, __version__ as catboost_version  # noqa: E402
from tools import pipe_burst_forecast as previous  # noqa: E402

OUTPUT = ROOT / "local-runtime" / "burst-forecast-v2"
VERSION = "a05-2024-catboost-rank-blend-v2"
BASE_NUMERIC = previous.NUMERIC
BASE_CATEGORICAL = previous.CATEGORICAL
BASE_FEATURES = BASE_NUMERIC + BASE_CATEGORICAL
STATIC_NUMERIC = BASE_NUMERIC + ["QDMS", "ZDMS"]
STATIC_CATEGORICAL = BASE_CATEGORICAL + ["ISSUB"]
STATIC_FEATURES = STATIC_NUMERIC + STATIC_CATEGORICAL
EXTRA = ["QDMS", "ZDMS", "ISSUB"]
FEATURES = list(dict.fromkeys(BASE_FEATURES + EXTRA))
FORBIDDEN = previous.FORBIDDEN | {"BURSTCNT", "BURSTDATE", "BURSTTIME", "BUSTRISK", "RISKLEVEL"}
assert not set(FEATURES) & FORBIDDEN


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_pipes(path: Path, year: int | None) -> pd.DataFrame:
    frame = previous.canonical_pipes(path, year)
    missing = set(EXTRA) - set(frame.columns)
    if missing:
        raise ValueError(f"v2 needs these additional pipe attribute columns: {sorted(missing)}")
    for column in STATIC_NUMERIC:
        frame[column] = pd.to_numeric(frame[column], errors="coerce")
    frame["ISSUB"] = frame["ISSUB"].astype("string").fillna("未知").astype(str)
    return frame


def new_model(positive_weight: float) -> CatBoostClassifier:
    return CatBoostClassifier(
        iterations=180, depth=4, learning_rate=.04, l2_leaf_reg=10,
        loss_function="Logloss", boosting_type="Ordered", verbose=False,
        thread_count=4, allow_writing_files=False, random_seed=20260927,
        class_weights=[1.0, positive_weight],
    )


def fit_models(frame: pd.DataFrame, y: np.ndarray) -> tuple[CatBoostClassifier, CatBoostClassifier]:
    first = new_model(1.0)
    first.fit(frame[BASE_FEATURES], y, cat_features=BASE_CATEGORICAL)
    second = new_model(float(np.sqrt((len(y) - y.sum()) / y.sum())))
    second.fit(frame[STATIC_FEATURES], y, cat_features=STATIC_CATEGORICAL)
    return first, second


def rank_scores(bundle: dict, frame: pd.DataFrame) -> np.ndarray:
    first = bundle["base_model"].predict_proba(frame[BASE_FEATURES])[:, 1]
    second = bundle["static_model"].predict_proba(frame[STATIC_FEATURES])[:, 1]
    n = len(frame)
    return (rankdata(first, method="average") + rankdata(second, method="average")) / (2 * n)


def load_model(path: Path) -> dict:
    manifest = json.loads((path.parent / "model-manifest.json").read_text(encoding="utf-8"))
    if manifest.get("modelSha256") != sha256(path):
        raise ValueError("Frozen v2 model hash does not match the manifest")
    if manifest.get("predictScriptSha256") != sha256(Path(__file__)):
        raise ValueError("v2 prediction script changed after training; use the frozen version")
    if manifest.get("2025LabelsUsed") is not False:
        raise ValueError("Manifest does not certify 2024-only model training")
    bundle = joblib.load(path)
    if bundle.get("model_version") != VERSION or bundle.get("features") != FEATURES:
        raise ValueError("v2 model schema/version differs")
    return bundle


def write_ranked(frame: pd.DataFrame, score: np.ndarray, output: Path,
                 year: int, fraction: float, assumption: str | None = None) -> None:
    ranked = pd.DataFrame({
        "pipe_id": frame["ID"].to_numpy(), "pipe_no": frame["BH"].to_numpy(),
        "model_score_not_calibrated_probability": score,
    })
    ranked = ranked.sort_values(
        ["model_score_not_calibrated_probability", "pipe_id"],
        ascending=[False, True], kind="stable").reset_index(drop=True)
    ranked.insert(0, "year", year)
    ranked.insert(1, "rank", np.arange(1, len(ranked) + 1))
    ranked["predicted_burst"] = ranked["rank"] <= max(1, int(np.ceil(len(ranked) * fraction)))
    ranked["model_version"] = VERSION
    ranked["top_10_percent_inspection"] = ranked["rank"] <= int(np.ceil(len(ranked) * .10))
    if assumption:
        ranked["input_assumption"] = assumption
    output.parent.mkdir(parents=True, exist_ok=True)
    ranked.to_csv(output, index=False, encoding="utf-8-sig")
    ranked.loc[ranked["predicted_burst"]].to_csv(
        output.with_name(output.stem + "-predicted-burst-pipes.csv"),
        index=False, encoding="utf-8-sig")


def train(args: argparse.Namespace) -> None:
    frame = read_pipes(args.pipes, 2024)
    counts = previous.event_counts(args.events, 2024)
    if set(counts.index) - set(frame["ID"]):
        raise ValueError("2024 event IDs are absent from pipe attributes")
    y = frame["ID"].map(counts).fillna(0).gt(0).astype(int).to_numpy()
    if y.sum() == 0:
        raise ValueError("No 2024 burst pipes")
    derived = np.array_equal(frame["ID"].map(counts).fillna(0).to_numpy(),
                             pd.to_numeric(frame["ACCID"], errors="coerce").fillna(0).to_numpy())
    if not derived:
        raise ValueError("2024 event/ACCID provenance differs; re-audit before training")
    first, second = fit_models(frame, y)
    fraction = float(y.mean())
    args.output.mkdir(parents=True, exist_ok=True)
    model_path = args.output / "burst-model-2024-v2.joblib"
    joblib.dump({"base_model": first, "static_model": second,
                 "model_version": VERSION, "features": FEATURES,
                 "selection_fraction": fraction, "trained_year": 2024,
                 "training_pipes": len(frame), "training_burst_pipes": int(y.sum()),
                 "data_provenance": "2024 events exactly reproduce ACCID"}, model_path)
    manifest = {
        "modelVersion": VERSION,
        "frozenAt": datetime.now().astimezone().isoformat(timespec="seconds"),
        "sourcePipesSha256": sha256(args.pipes), "sourceEventsSha256": sha256(args.events),
        "modelSha256": sha256(model_path),
        "predictScriptSha256": sha256(Path(__file__)),
        "catboostVersion": catboost_version,
        "2025LabelsUsed": False,
        "decisionFraction": fraction,
        "featureColumns": FEATURES,
        "rankBlend": "mean of full-input percentile ranks from two CatBoost models",
    }
    (args.output / "model-manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    pd.DataFrame(columns=["ID", "BH", *FEATURES]).to_csv(
        args.output / "2025-pipe-input-template.csv", index=False, encoding="utf-8-sig")
    pd.DataFrame(columns=["管道ID", "爆管日期"]).to_csv(
        args.output / "2025-actual-events-template.csv", index=False, encoding="utf-8-sig")
    print(json.dumps({"modelVersion": VERSION, "trainingPipes": len(frame),
                      "trainingBurstPipes": int(y.sum()), "modelPath": str(model_path),
                      "manifest": str(args.output / "model-manifest.json")},
                     ensure_ascii=False, indent=2))


def predict(args: argparse.Namespace) -> None:
    bundle = load_model(args.model)
    frame = read_pipes(args.pipes, args.year)
    write_ranked(frame, rank_scores(bundle, frame), args.out,
                 args.year, float(bundle["selection_fraction"]))
    print(f"Wrote ranked pipes and specific predicted-burst IDs: {args.out}")


def carry_forward(args: argparse.Namespace) -> None:
    bundle = load_model(args.model)
    frame = read_pipes(args.pipes, 2024)
    frame["PIPEAGE"] = frame["PIPEAGE"] + 1
    write_ranked(frame, rank_scores(bundle, frame), args.out, 2025,
                 float(bundle["selection_fraction"]),
                 "2024 static attributes carried forward; PIPEAGE +1; pipe changes unknown")
    print(f"Wrote provisional 2025 ranking from 2024 attributes: {args.out}")


def evaluate(args: argparse.Namespace) -> None:
    predicted = pd.read_csv(args.predictions, dtype={"pipe_id": str})
    if predicted.empty or not predicted["model_version"].eq(VERSION).all():
        raise ValueError("Prediction file is not entirely from frozen v2")
    previous.evaluate(args)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("train")
    p.add_argument("--pipes", type=Path, default=previous.DEFAULT_PIPES)
    p.add_argument("--events", type=Path, default=previous.DEFAULT_EVENTS)
    p.add_argument("--output", type=Path, default=OUTPUT)
    p.set_defaults(run=train)
    p = commands.add_parser("predict")
    p.add_argument("--model", type=Path, default=OUTPUT / "burst-model-2024-v2.joblib")
    p.add_argument("--pipes", type=Path, required=True)
    p.add_argument("--year", type=int, default=2025)
    p.add_argument("--out", type=Path, default=OUTPUT / "2025-predictions.csv")
    p.set_defaults(run=predict)
    p = commands.add_parser("carry-forward")
    p.add_argument("--model", type=Path, default=OUTPUT / "burst-model-2024-v2.joblib")
    p.add_argument("--pipes", type=Path, default=previous.DEFAULT_PIPES)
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
