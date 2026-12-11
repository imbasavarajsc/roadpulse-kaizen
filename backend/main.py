from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel
from typing import List
import numpy as np
from sklearn.cluster import DBSCAN

app = FastAPI(title="RoadPulse AI Backend")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


class SensorWindow(BaseModel):
    device_id: str
    lat: float
    lng: float
    speed_kmh: float
    z_accel: List[float]
    gyro_roll: List[float]
    timestamp: int


raw_events = []
clustered_hazards = []


def classify_window(z: List[float], gyro: List[float], speed: float):
    arr = np.array(z, dtype=float)
    if len(arr) < 4:
        return "noise", 0.0

    min_val, max_val = float(np.min(arr)), float(np.max(arr))
    min_idx, max_idx = int(np.argmin(arr)), int(np.argmax(arr))
    jerk = float(np.max(np.abs(np.diff(arr))))
    roll_peak = float(np.max(np.abs(gyro))) if gyro else 0.0
    amp = max_val - min_val

    # Sensitive limits so small shakes are detected
    if amp < 0.8 and jerk < 0.5:
        return "noise", 0.0

    # Pothole: wheel drops DOWN first (- then +)
    if min_idx < max_idx and min_val < -0.5:
        sev = min(1.0, round((abs(min_val) + jerk * 0.4 + roll_peak * 0.5) / 5.0, 2))
        return "pothole", sev

    # Speed breaker: wheel pushes UP first (+ then -)
    if max_idx < min_idx and max_val > 0.5:
        sev = min(1.0, round((max_val + jerk * 0.2) / 5.0, 2))
        return "speed_breaker", sev

    return ("pothole" if jerk > 0.8 else "noise"), round(min(1.0, amp / 6.0), 2)


def recluster_hazards():
    global clustered_hazards
    if not raw_events:
        clustered_hazards = []
        return

    coords = np.array([[e["lat"], e["lng"]] for e in raw_events])
    labels = DBSCAN(eps=0.00012, min_samples=1).fit_predict(coords)

    clusters = {}
    for ev, cid in zip(raw_events, labels):
        clusters.setdefault(int(cid), []).append(ev)

    out = []
    for cid, items in clusters.items():
        types = [x["type"] for x in items]
        out.append({
            "id": cid,
            "lat": round(float(np.mean([x["lat"] for x in items])), 6),
            "lng": round(float(np.mean([x["lng"] for x in items])), 6),
            "type": max(set(types), key=types.count),
            "severity": float(np.max([x["severity"] for x in items])),
            "report_count": len(items),
            "confirmed": len(set(x["device_id"] for x in items)) >= 2 or len(items) >= 2,
        })
    clustered_hazards = out


@app.get("/")
def health():
    return {"status": "RoadPulse backend running", "events": len(raw_events)}


@app.post("/api/sensor-window")
def ingest_window(data: SensorWindow):
    label, sev = classify_window(data.z_accel, data.gyro_roll, data.speed_kmh)
    if label != "noise":
        raw_events.append({
            "device_id": data.device_id,
            "lat": data.lat,
            "lng": data.lng,
            "type": label,
            "severity": sev,
            "timestamp": data.timestamp,
        })
        recluster_hazards()
    return {
        "classified_as": label,
        "hazard_type": label,
        "severity": sev,
        "total_hazards": len(clustered_hazards),
    }


@app.get("/api/hazards")
def get_hazards():
    return {"hazards": clustered_hazards}


@app.post("/api/demo/reset")
def reset_demo():
    raw_events.clear()
    clustered_hazards.clear()
    return {"status": "cleared"}