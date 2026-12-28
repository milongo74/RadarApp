#!/usr/bin/env python3
"""
Extracts Spain's DGT seatbelt & mobile phone cameras from the local PDF table
(Road, PK, Direction) and geocodes them to exact WGS84 coordinates + directional
bearing using:
  1) OpenStreetMap highway=milestone nodes along each road ref (with interpolation + bearing)
  2) DGT NAP camaras_datex2_v37.xml (roadName + kilometerPoint) exact/interpolated
  3) Official Spanish IGN CartoCiudad geocoder (road + integer km & km+1 -> interpolation + bearing)

Outputs:
  tools/dgt_seatbelt_cameras.csv  (canonical RadarApp CSV format)
"""

from __future__ import annotations

import csv
import json
import math
import os
import re
import sys
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from collections import defaultdict
from dataclasses import dataclass
from typing import Optional

import pymupdf

DGT_CAMERAS_V37_URL = "https://nap.dgt.es/datex2/v3/dgt/DevicePublication/camaras_datex2_v37.xml"
CARTOCIUDAD_URL = "https://www.cartociudad.es/geocoder/api/geocoder/candidatesJsonp"
OVERPASS_URLS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]
USER_AGENT = "RadarAppGeocoder/1.0 (+offline-car-navigation)"

ROMAN_TO_ARABIC = {
    "N-I": "N-1", "N-II": "N-2", "N-III": "N-3",
    "N-IV": "N-4", "N-V": "N-5", "N-VI": "N-6",
    "N-IA": "N-1A", "N-IIA": "N-2A", "N-IIIA": "N-3A",
    "N-IVA": "N-4A", "N-VA": "N-5A", "N-VIA": "N-6A",
}


@dataclass
class PdfCamera:
    road_raw: str
    road_norm: str
    pk: float
    sentido: str  # Creciente | Decreciente | Ambos


@dataclass
class RefPoint:
    pk: float
    lat: float
    lon: float
    source: str


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))


def bearing_deg(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dl = math.radians(lon2 - lon1)
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(y, x)) + 360.0) % 360.0


def norm_road(road: str) -> str:
    r = (
        road.upper()
        .replace("\u00a0", " ")
        .replace("\u2010", "-")
        .replace("\u2011", "-")
        .replace("\u2013", "-")
        .replace("\u2212", "-")
        .strip()
    )
    r = re.sub(r"\s+", "-", r)
    r = re.sub(r"-+", "-", r)
    return ROMAN_TO_ARABIC.get(r, r)


def road_variants(road_raw: str) -> list[str]:
    r = norm_road(road_raw)
    out = {r, road_raw.upper().strip()}
    for rom, arab in ROMAN_TO_ARABIC.items():
        if r == rom or r == arab:
            out.add(rom)
            out.add(arab)
    if len(r) > 3 and r[-1].isalpha() and r[-2].isdigit():
        out.add(r[:-1] + r[-1].lower())
    out.add(r.replace("-", ""))
    return sorted(out)


def parse_spanish_pk(raw: str) -> Optional[float]:
    s = raw.strip()
    # Spanish thousands dot + decimal comma: e.g. "1.073,1" -> "1073.1"
    if re.match(r"^\d{1,2}\.\d{3}(?:,\d+)?$", s):
        s = s.replace(".", "").replace(",", ".")
    else:
        s = s.replace(",", ".")
    try:
        return float(s)
    except ValueError:
        return None


def parse_pdf(pdf_path: str) -> list[PdfCamera]:
    doc = pymupdf.open(pdf_path)
    cameras: list[PdfCamera] = []
    sentido_count = 0
    unmatched_sentidos = []
    road_pat = r"[A-Z]{1,4}(?:[-\s][0-9A-Za-z.]+)+|[A-Z]{1,4}[0-9]+[A-Za-z]?"
    pk_pat = r"\d{1,4}(?:\.\d{3})?(?:[.,]\d+)?"
    for page in doc:
        text = page.get_text("text")
        lines = [
            l.replace("\u00a0", " ")
             .replace("\u2010", "-")
             .replace("\u2011", "-")
             .replace("\u2013", "-")
             .replace("\u2212", "-")
             .strip()
            for l in text.splitlines()
        ]
        i = 0
        while i < len(lines):
            line = lines[i]
            if re.search(r"\b(Creciente|Decreciente)\b", line, re.I):
                sentido_count += 1
            m = re.match(
                rf"^({road_pat})\s+({pk_pat})\s+(Creciente|Decreciente|Ambos)$",
                line,
                re.I,
            )
            if m:
                pk_val = parse_spanish_pk(m.group(2))
                if pk_val is not None:
                    road_raw = re.sub(r"\s+", "-", m.group(1).strip().upper())
                    cameras.append(PdfCamera(road_raw, norm_road(road_raw), pk_val, m.group(3).capitalize()))
            elif i + 2 < len(lines):
                l0, l1, l2 = lines[i], lines[i + 1], lines[i + 2]
                if (
                    re.match(rf"^({road_pat})$", l0, re.I)
                    and re.match(rf"^({pk_pat})$", l1)
                    and re.match(r"^(Creciente|Decreciente|Ambos)$", l2, re.I)
                ):
                    pk_val = parse_spanish_pk(l1)
                    if pk_val is not None:
                        road_raw = re.sub(r"\s+", "-", l0.strip().upper())
                        cameras.append(PdfCamera(road_raw, norm_road(road_raw), pk_val, l2.capitalize()))
                        i += 2
                elif re.search(r"\b(Creciente|Decreciente)\b", line, re.I):
                    unmatched_sentidos.append((lines[max(0, i-2):i+2]))
            i += 1
    seen = set()
    unique_cams = []
    for c in cameras:
        k = (c.road_norm, round(c.pk, 3), c.sentido)
        if k not in seen:
            seen.add(k)
            unique_cams.append(c)
    print(f"PDF parsed: {len(cameras)} rows ({len(unique_cams)} unique; Creciente/Decreciente lines: {sentido_count})")
    if unmatched_sentidos:
        print(f"  Unmatched sentido contexts ({len(unmatched_sentidos)}):", unmatched_sentidos[:5])
    return unique_cams


def fetch_dgt_camera_refs() -> dict[str, list[RefPoint]]:
    print("Downloading DGT camaras_datex2_v37.xml...")
    req = urllib.request.Request(DGT_CAMERAS_V37_URL, headers={"User-Agent": USER_AGENT})
    data = urllib.request.urlopen(req, timeout=30).read()
    root = ET.fromstring(data)
    by_road: dict[str, list[RefPoint]] = defaultdict(list)

    for dev in root.iter():
        if dev.tag.split("}")[-1] != "device":
            continue
        road = km = lat = lon = None
        for ch in dev.iter():
            t = ch.tag.split("}")[-1]
            if not ch.text or not ch.text.strip():
                continue
            val = ch.text.strip()
            if t == "roadName" and not road:
                road = val
            elif t == "kilometerPoint" and not km:
                km = val
            elif t == "latitude" and not lat:
                lat = val
            elif t == "longitude" and not lon:
                lon = val
        if road and km and lat and lon:
            try:
                pk_f = float(km.replace(",", "."))
                lat_f, lon_f = float(lat), float(lon)
                if 27.0 <= lat_f <= 44.5 and -19.0 <= lon_f <= 5.0:
                    by_road[norm_road(road)].append(RefPoint(pk_f, lat_f, lon_f, "DGT_CAM"))
            except ValueError:
                pass
    print(f"  -> DGT camera reference roads: {len(by_road)} ({sum(len(v) for v in by_road.values())} points)")
    return by_road


def query_overpass(ql: str) -> dict:
    payload = urllib.parse.urlencode({"data": ql}).encode("utf-8")
    last_err = None
    for url in OVERPASS_URLS:
        for _ in range(2):
            try:
                req = urllib.request.Request(url, data=payload, headers={"User-Agent": USER_AGENT})
                raw = urllib.request.urlopen(req, timeout=90).read()
                return json.loads(raw.decode("utf-8"))
            except Exception as e:
                last_err = e
                time.sleep(3)
    raise RuntimeError(f"Overpass error: {last_err}")


def parse_distance_km(raw: Optional[str]) -> Optional[float]:
    if not raw:
        return None
    s = raw.strip().lower().replace(",", ".")
    m = re.match(r"^(\d+(?:\.\d+)?)\s*(km|m)?$", s)
    if not m:
        return None
    v = float(m.group(1))
    return v / 1000.0 if m.group(2) == "m" else v


def fetch_osm_milestones(roads: list[str]) -> dict[str, list[RefPoint]]:
    print(f"Querying OSM highway=milestone for {len(roads)} distinct roads...")
    variant_to_norm: dict[str, str] = {}
    for r in roads:
        rn = norm_road(r)
        for v in road_variants(r):
            variant_to_norm[v] = rn

    all_refs = sorted(set(variant_to_norm.keys()))
    by_road: dict[str, list[RefPoint]] = defaultdict(list)

    batch_size = 35
    for idx in range(0, len(all_refs), batch_size):
        batch = all_refs[idx : idx + batch_size]
        escaped = "|".join(re.escape(x) for x in batch)
        ql = f"""
[out:json][timeout:60];
area["ISO3166-1"="ES"]["admin_level"="2"]->.a;
(
  way["highway"]["ref"~"^({escaped})$"](area.a)->.w;
  node(w.w)["highway"="milestone"];
  node["highway"="milestone"]["ref"~"^({escaped})$"](area.a);
);
out body;
"""
        data = query_overpass(ql)
        elements = data.get("elements", [])

        node_roads: dict[int, set[str]] = defaultdict(set)
        milestones: list[dict] = []
        for el in elements:
            if el.get("type") == "way":
                wref = el.get("tags", {}).get("ref", "")
                for part in re.split(r"[;,/]", wref):
                    p = part.strip().upper()
                    if p in variant_to_norm:
                        rn = variant_to_norm[p]
                        for nid in el.get("nodes", []):
                            node_roads[nid].add(rn)
            elif el.get("type") == "node" and el.get("tags", {}).get("highway") == "milestone":
                milestones.append(el)

        for m in milestones:
            tags = m.get("tags", {})
            pk = parse_distance_km(tags.get("distance") or tags.get("pk") or tags.get("milestone"))
            if pk is None:
                continue
            lat, lon = m.get("lat"), m.get("lon")
            if lat is None or lon is None:
                continue
            matched_roads = set(node_roads.get(m["id"], set()))
            mref = tags.get("ref", "")
            for part in re.split(r"[;,/]", mref):
                p = part.strip().upper()
                if p in variant_to_norm:
                    matched_roads.add(variant_to_norm[p])
            for rn in matched_roads:
                by_road[rn].append(RefPoint(pk, lat, lon, "OSM_MS"))

        time.sleep(1.0)

    print(f"  -> OSM milestones matched {len(by_road)} roads ({sum(len(v) for v in by_road.values())} milestones)")
    return by_road


_carto_cache: dict[tuple[str, int], Optional[tuple[float, float]]] = {}


def query_cartociudad_km(road_variants_list: list[str], km_int: int) -> Optional[tuple[float, float]]:
    if km_int < 0:
        return None
    cache_key = (road_variants_list[0], km_int)
    if cache_key in _carto_cache:
        return _carto_cache[cache_key]

    # Normalize expected road tokens (e.g. "N-634", "N634", "N-IV")
    expected_tokens = {v.upper().replace("-", "") for v in road_variants_list}

    for rv in road_variants_list[:3]:
        q = f"{rv} {km_int}"
        url = f"{CARTOCIUDAD_URL}?q={urllib.parse.quote(q)}&limit=5"
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            raw = urllib.request.urlopen(req, timeout=12).read().decode("utf-8")
            if raw.startswith("callback(") and raw.endswith(")"):
                raw = raw[9:-1]
            items = json.loads(raw)
        except Exception:
            continue

        for item in items:
            if item.get("type") != "portal":
                continue
            addr = (item.get("address") or "").upper()
            pnum = item.get("portalNumber")
            lat = item.get("lat")
            lng = item.get("lng")
            if lat is None or lng is None:
                continue
            if pnum is not None and int(pnum) != km_int:
                continue
            # Ensure the address starts with the exact road token (prevents N-340 matching N-344!)
            first_tok = re.split(r"[\s,]+", addr.strip())[0].replace("-", "")
            if first_tok in expected_tokens:
                res = (float(lat), float(lng))
                _carto_cache[cache_key] = res
                return res
        time.sleep(0.08)

    _carto_cache[cache_key] = None
    return None


def geocode_via_cartociudad(cam: PdfCamera) -> Optional[tuple[float, float, Optional[float], str]]:
    variants = road_variants(cam.road_raw)
    # Prefer hyphenated form first (e.g. N-634, AC-543, A-4)
    variants = sorted(variants, key=lambda v: (0 if "-" in v else 1, len(v)))
    k0 = int(math.floor(cam.pk))
    frac = cam.pk - k0

    p0 = query_cartociudad_km(variants, k0)
    p1 = query_cartociudad_km(variants, k0 + 1)

    if p0 and p1:
        d = haversine_m(p0[0], p0[1], p1[0], p1[1])
        if 100.0 <= d <= 2200.0:
            lat = p0[0] + frac * (p1[0] - p0[0])
            lon = p0[1] + frac * (p1[1] - p0[1])
            brg = bearing_deg(p0[0], p0[1], p1[0], p1[1])
            if cam.sentido == "Decreciente":
                brg = (brg + 180.0) % 360.0
            return lat, lon, round(brg, 1), "cartociudad:interp"

    if p0:
        # Try k0-1 for bearing
        pm = query_cartociudad_km(variants, k0 - 1)
        brg = None
        if pm and 100.0 <= haversine_m(pm[0], pm[1], p0[0], p0[1]) <= 2200.0:
            brg = bearing_deg(pm[0], pm[1], p0[0], p0[1])
            if cam.sentido == "Decreciente":
                brg = (brg + 180.0) % 360.0
            brg = round(brg, 1)
        return p0[0], p0[1], brg, "cartociudad:k0"

    if p1:
        p2 = query_cartociudad_km(variants, k0 + 2)
        brg = None
        if p2 and 100.0 <= haversine_m(p1[0], p1[1], p2[0], p2[1]) <= 2200.0:
            brg = bearing_deg(p1[0], p1[1], p2[0], p2[1])
            if cam.sentido == "Decreciente":
                brg = (brg + 180.0) % 360.0
            brg = round(brg, 1)
        return p1[0], p1[1], brg, "cartociudad:k1"

    return None


def interpolate_pk(
    target_pk: float,
    sentido: str,
    refs: list[RefPoint],
) -> Optional[tuple[float, float, Optional[float], str]]:
    if not refs:
        return None
    sorted_refs = sorted(refs, key=lambda r: r.pk)

    exact = [r for r in sorted_refs if abs(r.pk - target_pk) <= 0.08]
    if exact:
        best = min(exact, key=lambda r: abs(r.pk - target_pk))
        brg = estimate_bearing(best, sorted_refs, sentido)
        return best.lat, best.lon, brg, f"exact:{best.source}"

    lowers = [r for r in sorted_refs if r.pk < target_pk]
    highers = [r for r in sorted_refs if r.pk > target_pk]
    if lowers and highers:
        lo, hi = lowers[-1], highers[0]
        dpk = hi.pk - lo.pk
        if 0.05 <= dpk <= 15.0:
            dist_m = haversine_m(lo.lat, lo.lon, hi.lat, hi.lon)
            if dist_m <= dpk * 1500.0 + 400.0:
                t = (target_pk - lo.pk) / dpk
                lat = lo.lat + t * (hi.lat - lo.lat)
                lon = lo.lon + t * (hi.lon - lo.lon)
                brg = bearing_deg(lo.lat, lo.lon, hi.lat, hi.lon)
                if sentido == "Decreciente":
                    brg = (brg + 180.0) % 360.0
                return lat, lon, round(brg, 1), f"interp:{lo.source}"

    return None


def estimate_bearing(anchor: RefPoint, sorted_refs: list[RefPoint], sentido: str) -> Optional[float]:
    candidates = [r for r in sorted_refs if 0.3 <= abs(r.pk - anchor.pk) <= 15.0]
    if not candidates:
        return None
    other = min(candidates, key=lambda r: abs(r.pk - anchor.pk))
    if haversine_m(anchor.lat, anchor.lon, other.lat, other.lon) < 50.0:
        return None
    brg = (
        bearing_deg(anchor.lat, anchor.lon, other.lat, other.lon)
        if other.pk > anchor.pk
        else bearing_deg(other.lat, other.lon, anchor.lat, anchor.lon)
    )
    if sentido == "Decreciente":
        brg = (brg + 180.0) % 360.0
    return round(brg, 1)


def main() -> int:
    project_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    pdf_path = os.path.join(project_root, "Cámaras de cinturón y móvil.pdf")
    out_csv = os.path.join(project_root, "tools", "dgt_seatbelt_cameras.csv")

    cameras = parse_pdf(pdf_path)

    # 1) Official DGT camera refs (fast single XML)
    dgt_refs = fetch_dgt_camera_refs()

    # 2) Geocode primarily via official Spanish IGN CartoCiudad (road + km & km+1 -> ~15m precision + bearing)
    print(f"Geocoding {len(cameras)} cameras via official IGN CartoCiudad...")
    results_map: dict[int, tuple[float, float, Optional[float], str]] = {}
    still_missing: list[tuple[int, PdfCamera]] = []

    for idx, cam in enumerate(cameras):
        res = geocode_via_cartociudad(cam)
        if res is None:
            res = interpolate_pk(cam.pk, cam.sentido, dgt_refs.get(cam.road_norm, []))
        if res is not None:
            results_map[idx] = res
        else:
            still_missing.append((idx, cam))

    print(f"  -> After IGN CartoCiudad + DGT XML: {len(results_map)} / {len(cameras)} resolved ({len(still_missing)} remaining)")

    # 3) Query OSM milestones ONLY for the remaining few roads not in CartoCiudad
    if still_missing:
        rem_roads = sorted(set(c.road_raw for _, c in still_missing))
        try:
            osm_refs = fetch_osm_milestones(rem_roads)
            for idx, cam in list(still_missing):
                res = interpolate_pk(cam.pk, cam.sentido, osm_refs.get(cam.road_norm, []))
                if res is not None:
                    results_map[idx] = res
                    still_missing.remove((idx, cam))
        except Exception as e:
            print(f"  ! OSM fallback warning: {e}")

    geocoded = []
    missed = [cam for _, cam in still_missing]
    for idx, cam in enumerate(cameras):
        res = results_map.get(idx)
        if res is None:
            continue
        lat, lon, brg, method = res
        dir_type = "ONE_WAY" if (brg is not None and cam.sentido in ("Creciente", "Decreciente")) else "ALL"
        geocoded.append({
            "external_id": f"dgt:seatbelt:{cam.road_norm}:{cam.pk:.3f}:{cam.sentido[0].lower()}:{idx + 1}",
            "country": "ES",
            "type": "SEATBELT_PHONE",
            "lat": f"{lat:.6f}",
            "lon": f"{lon:.6f}",
            "speed_limit_kmh": 0,
            "direction_type": dir_type,
            "bearing_deg": "" if brg is None else f"{brg:.1f}",
            "section_pair_id": "",
            "road_name": cam.road_raw,
            "km_point": f"{cam.pk:g}",
            "source": "DGT_SEATBELT",
        })

    with open(out_csv, "w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(
            f,
            fieldnames=[
                "external_id", "country", "type", "lat", "lon", "speed_limit_kmh",
                "direction_type", "bearing_deg", "section_pair_id", "road_name", "km_point", "source",
            ],
        )
        writer.writeheader()
        writer.writerows(geocoded)

    with_brg = sum(1 for g in geocoded if g["bearing_deg"])
    print(f"\nGeocoded successfully: {len(geocoded)} / {len(cameras)} ({100.0 * len(geocoded) / max(1, len(cameras)):.1f}%)")
    print(f"  With exact directional bearing: {with_brg}")
    print(f"Saved to: {out_csv}")
    if missed:
        print(f"Remaining missed ({len(missed)}):")
        for m in missed:
            print(f"  {m.road_raw} (norm={m.road_norm}) PK {m.pk} {m.sentido}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
