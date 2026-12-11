
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel
from typing import List
import time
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
active_devices = set()

# Anti-Fake-Pulse & Municipal Tracking State
speed_gate_enabled = False  # False = Indoor Demo Mode, True = Real-Road Speed Filter (>= 8 km/h)
blocked_fakes = 0
repaired_count = 0

latest_telemetry = {
    "device_id": "Waiting for node...",
    "z_accel": [0.0] * 25,
    "classified_as": "idle",
    "severity_10": 0.0,
    "peak_z": 0.0,
    "timestamp": 0,
}


def classify_window(z: List[float], gyro: List[float], speed: float):
    arr = np.array(z, dtype=float)
    if len(arr) < 4:
        return "noise", 0.0

    min_val, max_val = float(np.min(arr)), float(np.max(arr))
    min_idx, max_idx = int(np.argmin(arr)), int(np.argmax(arr))
    jerk = float(np.max(np.abs(np.diff(arr))))
    roll_peak = float(np.max(np.abs(gyro))) if gyro else 0.0
    amp = max_val - min_val

    # LAYER 1: Table / Resting Micro-Vibration Filter (ignores phone sitting on table)
    if amp < 1.4 and jerk < 0.9:
        return "noise", 0.0

    # LAYER 2: Phone Drop / Tumble Filter (extreme spin = dropped phone, not a road bump)
    if roll_peak > 3.5:
        return "rejected_drop", 0.0

    # LAYER 3: Speed-Gate Filter (blocks stationary shakes when Real-Road Mode is ON)
    if speed_gate_enabled and speed < 8.0:
        return "rejected_stationary", 0.0

    # Pothole: wheel drops DOWN first (- then +)
    if min_idx < max_idx and min_val < -0.7:
        sev = min(1.0, round((abs(min_val) + jerk * 0.4 + roll_peak * 0.5) / 5.0, 2))
        return "pothole", sev

    # Speed breaker: wheel pushes UP first (+ then -)
    if max_idx < min_idx and max_val > 0.7:
        sev = min(1.0, round((max_val + jerk * 0.2) / 5.0, 2))
        return "speed_breaker", sev

    return ("pothole" if jerk > 1.2 else "noise"), round(min(1.0, amp / 6.0), 2)


def get_priority(severity_10: float) -> str:
    if severity_10 >= 7.5:
        return "CRITICAL"
    if severity_10 >= 4.5:
        return "HIGH"
    return "MEDIUM"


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
        devices = sorted(list(set(x["device_id"] for x in items)))
        max_sev = float(np.max([x["severity"] for x in items]))
        sev_10 = round(max(1.0, min(10.0, max_sev * 10.0)), 1)

        out.append({
            "id": cid,
            "lat": round(float(np.mean([x["lat"] for x in items])), 6),
            "lng": round(float(np.mean([x["lng"] for x in items])), 6),
            "type": max(set(types), key=types.count),
            "severity": max_sev,
            "severity_10": sev_10,
            "priority": get_priority(sev_10),
            "report_count": len(items),
            "unique_devices": len(devices),
            "devices": devices,
            "confirmed": len(devices) >= 2 or len(items) >= 2,
            "last_seen": max(x["timestamp"] for x in items),
        })
    clustered_hazards = out


@app.get("/")
def health():
    return {"status": "RoadPulse backend running", "events": len(raw_events)}


@app.post("/api/sensor-window")
def ingest_window(data: SensorWindow):
    global latest_telemetry, blocked_fakes
    active_devices.add(data.device_id)

    label, sev = classify_window(data.z_accel, data.gyro_roll, data.speed_kmh)
    is_real_hazard = label in ("pothole", "speed_breaker")
    sev_10 = round(sev * 10.0, 1) if is_real_hazard else 0.0
    peak_z = round(float(np.max(np.abs(data.z_accel))), 2) if data.z_accel else 0.0

    if label in ("rejected_drop", "rejected_stationary"):
        blocked_fakes += 1

    latest_telemetry = {
        "device_id": data.device_id,
        "z_accel": data.z_accel[-50:],
        "classified_as": label,
        "severity_10": sev_10,
        "peak_z": peak_z,
        "timestamp": int(time.time() * 1000),
    }

    if is_real_hazard:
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
        "severity_10": sev_10,
        "total_hazards": len(clustered_hazards),
    }


@app.post("/api/config/speed-gate")
def toggle_speed_gate():
    global speed_gate_enabled
    speed_gate_enabled = not speed_gate_enabled
    return {"speed_gate_enabled": speed_gate_enabled}


@app.post("/api/hazards/{hazard_id}/resolve")
def resolve_hazard(hazard_id: int):
    global raw_events, repaired_count
    target = next((h for h in clustered_hazards if h["id"] == hazard_id), None)
    if not target:
        return {"status": "not_found"}

    # Remove all raw events belonging to this repaired cluster
    raw_events = [
        e for e in raw_events
        if np.hypot(e["lat"] - target["lat"], e["lng"] - target["lng"]) > 0.00025
    ]
    repaired_count += 1
    recluster_hazards()
    return {"status": "repaired", "repaired_count": repaired_count}


@app.get("/api/hazards")
def get_hazards():
    verified_count = sum(1 for h in clustered_hazards if h["confirmed"])
    return {
        "hazards": clustered_hazards,
        "stats": {
            "total_hazards": len(clustered_hazards),
            "verified_clusters": verified_count,
            "raw_reports": len(raw_events),
            "active_nodes": len(active_devices),
            "blocked_fakes": blocked_fakes,
            "repaired_count": repaired_count,
            "speed_gate_enabled": speed_gate_enabled,
        },
        "latest_telemetry": latest_telemetry,
    }


@app.post("/api/demo/reset")
def reset_demo():
    global latest_telemetry, blocked_fakes, repaired_count
    raw_events.clear()
    clustered_hazards.clear()
    active_devices.clear()
    blocked_fakes = 0
    repaired_count = 0
    latest_telemetry = {
        "device_id": "Waiting for node...",
        "z_accel": [0.0] * 25,
        "classified_as": "idle",
        "severity_10": 0.0,
        "peak_z": 0.0,
        "timestamp": 0,
    }
    return {"status": "cleared"}