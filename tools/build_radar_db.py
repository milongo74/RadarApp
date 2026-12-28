#!/usr/bin/env python3
"""
Generador de base de datos inicial de radares para RadarApp (España y Portugal).

Fuentes abiertas utilizadas:
1. DGT NAP (España, red estatal) - DATEX II XML:
   https://nap.dgt.es/datex2/dgt/PredefinedLocationsPublication/radares/content.xml
2. Servei Català de Trànsit (Cataluña) - radars.txt (ETRS89 UTM 31N):
   https://transit.gencat.cat/web/.content/documents/seguretat_viaria/radars.txt
3. OpenStreetMap vía Overpass API (España incl. País Vasco/urbanos/foto-rojo y Portugal incl. SINCRO/ANSR):
   https://overpass-api.de/api/interpreter

Salida:
   app/src/main/assets/radars_seed.csv.gz
"""

from __future__ import annotations

import csv
import gzip
import io
import json
import math
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from collections import Counter
from dataclasses import dataclass
from typing import Optional

DGT_XML_URL = "https://nap.dgt.es/datex2/dgt/PredefinedLocationsPublication/radares/content.xml"
DGT_INVIVE_XML_URL = "https://nap.dgt.es/datex2/dgt/PredefinedLocationsPublication/tramos_invive/content.xml"
SCT_TXT_URL = "https://transit.gencat.cat/web/.content/documents/seguretat_viaria/radars.txt"
OVERPASS_URLS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]

USER_AGENT = "RadarAppDBBuilder/1.0 (+offline-car-navigation)"


@dataclass
class RadarRecord:
    external_id: str
    country: str          # ES | PT
    type: str             # FIXED | SECTION_START | SECTION_END | RED_LIGHT | MOBILE_ZONE
    lat: float
    lon: float
    speed_limit_kmh: int  # 0 if unknown
    direction_type: str   # ALL | ONE_WAY | BI_DIRECTIONAL
    bearing_deg: Optional[float]
    section_pair_id: str
    road_name: str
    km_point: str
    source: str           # DGT | SCT | OSM


def http_get(url: str, data: Optional[bytes] = None, timeout: int = 60) -> bytes:
    req = urllib.request.Request(
        url,
        data=data,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "*/*",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6371000.0
    phi1, phi2 = math.radians(lat1), math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlambda = math.radians(lon2 - lon1)
    a = math.sin(dphi / 2.0) ** 2 + math.cos(phi1) * math.cos(phi2) * math.sin(dlambda / 2.0) ** 2
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))


def bearing_deg(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    phi1, phi2 = math.radians(lat1), math.radians(lat2)
    dlambda = math.radians(lon2 - lon1)
    y = math.sin(dlambda) * math.cos(phi2)
    x = math.cos(phi1) * math.sin(phi2) - math.sin(phi1) * math.cos(phi2) * math.cos(dlambda)
    return (math.degrees(math.atan2(y, x)) + 360.0) % 360.0


def angle_diff_deg(a: float, b: float) -> float:
    d = abs(a - b) % 360.0
    return 360.0 - d if d > 180.0 else d


def utm31n_to_wgs84(easting: float, northing: float) -> tuple[float, float]:
    """Convert ETRS89 / WGS84 UTM Zone 31N (Cataluña) to (lat, lon) in degrees."""
    a = 6378137.0
    f = 1.0 / 298.257223563
    e2 = 2 * f - f * f
    e_prime2 = e2 / (1.0 - e2)
    k0 = 0.9996
    lon0 = math.radians(3.0)  # Central meridian for zone 31N = 3° E

    x = easting - 500000.0
    y = northing
    m = y / k0
    mu = m / (a * (1.0 - e2 / 4.0 - 3.0 * e2**2 / 64.0 - 5.0 * e2**3 / 256.0))

    e1 = (1.0 - math.sqrt(1.0 - e2)) / (1.0 + math.sqrt(1.0 - e2))
    j1 = 3.0 * e1 / 2.0 - 27.0 * e1**3 / 32.0
    j2 = 21.0 * e1**2 / 16.0 - 55.0 * e1**4 / 32.0
    j3 = 151.0 * e1**3 / 96.0
    j4 = 1097.0 * e1**4 / 512.0

    fp = (
        mu
        + j1 * math.sin(2.0 * mu)
        + j2 * math.sin(4.0 * mu)
        + j3 * math.sin(6.0 * mu)
        + j4 * math.sin(8.0 * mu)
    )

    sin_fp = math.sin(fp)
    cos_fp = math.cos(fp)
    tan_fp = math.tan(fp)

    c1 = e_prime2 * cos_fp**2
    t1 = tan_fp**2
    r1 = a * (1.0 - e2) / ((1.0 - e2 * sin_fp**2) ** 1.5)
    n1 = a / math.sqrt(1.0 - e2 * sin_fp**2)
    d = x / (n1 * k0)

    q1 = n1 * tan_fp / r1
    q2 = d**2 / 2.0
    q3 = (5.0 + 3.0 * t1 + 10.0 * c1 - 4.0 * c1**2 - 9.0 * e_prime2) * d**4 / 24.0
    q4 = (61.0 + 90.0 * t1 + 298.0 * c1 + 45.0 * t1**2 - 3.0 * c1**2 - 252.0 * e_prime2) * d**6 / 720.0
    lat = fp - q1 * (q2 - q3 + q4)

    q5 = d
    q6 = (1.0 + 2.0 * t1 + c1) * d**3 / 6.0
    q7 = (5.0 - 2.0 * c1 + 28.0 * t1 - 3.0 * c1**2 + 8.0 * e_prime2 + 24.0 * t1**2) * d**5 / 120.0
    lon = lon0 + (q5 - q6 + q7) / cos_fp

    return math.degrees(lat), math.degrees(lon)


def parse_speed(raw: Optional[str]) -> int:
    if not raw:
        return 0
    m = re.search(r"\d+", str(raw))
    if not m:
        return 0
    val = int(m.group(0))
    return val if 10 <= val <= 150 else 0


def parse_osm_direction(raw: Optional[str]) -> tuple[str, Optional[float]]:
    if not raw:
        return "ALL", None
    text = raw.strip().upper()
    cardinals = {
        "N": 0.0, "NNE": 22.5, "NE": 45.0, "ENE": 67.5,
        "E": 90.0, "ESE": 112.5, "SE": 135.0, "SSE": 157.5,
        "S": 180.0, "SSW": 202.5, "SW": 225.0, "WSW": 247.5,
        "W": 270.0, "WNW": 292.5, "NW": 315.0, "NNW": 337.5,
    }
    parts = [p.strip() for p in re.split(r"[;,]", text) if p.strip()]
    angles: list[float] = []
    for p in parts:
        if p in cardinals:
            angles.append(cardinals[p])
        else:
            m = re.match(r"^(-?\d+(?:\.\d+)?)$", p)
            if m:
                angles.append(float(m.group(1)) % 360.0)
    if not angles:
        return "ALL", None
    if len(angles) == 1:
        return "ONE_WAY", round(angles[0], 1)
    if len(angles) >= 2 and abs(angle_diff_deg(angles[0], angles[1]) - 180.0) <= 30.0:
        return "BI_DIRECTIONAL", round(angles[0], 1)
    return "ONE_WAY", round(angles[0], 1)


def is_valid_iberia_coord(lat: float, lon: float) -> bool:
    # Península Ibérica, Baleares, Canarias, Azores, Madeira, Ceuta y Melilla
    in_mainland = 35.0 <= lat <= 44.5 and -10.5 <= lon <= 5.0
    in_canary_madeira_azores = 27.0 <= lat <= 40.5 and -32.0 <= lon <= -13.0
    return in_mainland or in_canary_madeira_azores


def clean_str(val: Optional[str]) -> str:
    if not val:
        return ""
    return re.sub(r"[\r\n\t,]+", " ", val).strip()


def fetch_dgt() -> list[RadarRecord]:
    print("[1/4] Descargando DGT NAP XML...")
    data = http_get(DGT_XML_URL, timeout=30)
    root = ET.fromstring(data)
    ns = {"d": "http://datex2.eu/schema/1_0/1_0"}
    records: list[RadarRecord] = []

    for loc_set in root.findall(".//d:predefinedLocationSet", ns):
        set_id = loc_set.attrib.get("id", "")
        is_section = "VelocidadMedia" in set_id

        for loc in loc_set.findall("d:predefinedLocation", ns):
            loc_id = loc.attrib.get("id", "")
            name_el = loc.find("d:predefinedLocationName/d:value", ns)
            code = clean_str(name_el.text if name_el is not None else loc_id)

            if is_section:
                from_pt = loc.find(".//d:tpeglinearLocation/d:from", ns)
                to_pt = loc.find(".//d:tpeglinearLocation/d:to", ns)
                if from_pt is None or to_pt is None:
                    continue
                f_lat_el = from_pt.find("d:pointCoordinates/d:latitude", ns)
                f_lon_el = from_pt.find("d:pointCoordinates/d:longitude", ns)
                t_lat_el = to_pt.find("d:pointCoordinates/d:latitude", ns)
                t_lon_el = to_pt.find("d:pointCoordinates/d:longitude", ns)
                if None in (f_lat_el, f_lon_el, t_lat_el, t_lon_el):
                    continue
                try:
                    f_lat, f_lon = float(f_lat_el.text), float(f_lon_el.text)
                    t_lat, t_lon = float(t_lat_el.text), float(t_lon_el.text)
                except (TypeError, ValueError):
                    continue
                if not (is_valid_iberia_coord(f_lat, f_lon) and is_valid_iberia_coord(t_lat, t_lon)):
                    continue
                road = ""
                for name_node in from_pt.findall("d:name", ns):
                    desc_type = name_node.find("d:tpegDescriptorType", ns)
                    desc_val = name_node.find("d:descriptor/d:value", ns)
                    if desc_type is not None and desc_type.text == "linkName" and desc_val is not None:
                        road = clean_str(desc_val.text)
                        break

                pair_id = f"dgt_sec_{code}"
                brg = round(bearing_deg(f_lat, f_lon, t_lat, t_lon), 1)
                records.append(
                    RadarRecord(
                        external_id=f"dgt:sec_start:{code}",
                        country="ES",
                        type="SECTION_START",
                        lat=round(f_lat, 6),
                        lon=round(f_lon, 6),
                        speed_limit_kmh=0,
                        direction_type="ONE_WAY",
                        bearing_deg=brg,
                        section_pair_id=pair_id,
                        road_name=road,
                        km_point="",
                        source="DGT",
                    )
                )
                records.append(
                    RadarRecord(
                        external_id=f"dgt:sec_end:{code}",
                        country="ES",
                        type="SECTION_END",
                        lat=round(t_lat, 6),
                        lon=round(t_lon, 6),
                        speed_limit_kmh=0,
                        direction_type="ONE_WAY",
                        bearing_deg=brg,
                        section_pair_id=pair_id,
                        road_name=road,
                        km_point="",
                        source="DGT",
                    )
                )
            else:
                coord_el = loc.find(".//d:pointCoordinates", ns)
                if coord_el is None:
                    continue
                lat_el = coord_el.find("d:latitude", ns)
                lon_el = coord_el.find("d:longitude", ns)
                if lat_el is None or lon_el is None:
                    continue
                try:
                    lat, lon = float(lat_el.text), float(lon_el.text)
                except (TypeError, ValueError):
                    continue
                if not is_valid_iberia_coord(lat, lon):
                    continue
                road = ""
                for name_node in loc.findall(".//d:name", ns):
                    desc_type = name_node.find("d:tpegDescriptorType", ns)
                    desc_val = name_node.find("d:descriptor/d:value", ns)
                    if desc_type is not None and desc_type.text == "linkName" and desc_val is not None:
                        road = clean_str(desc_val.text)
                        break
                records.append(
                    RadarRecord(
                        external_id=f"dgt:fixed:{code}",
                        country="ES",
                        type="FIXED",
                        lat=round(lat, 6),
                        lon=round(lon, 6),
                        speed_limit_kmh=0,
                        direction_type="ALL",
                        bearing_deg=None,
                        section_pair_id="",
                        road_name=road,
                        km_point="",
                        source="DGT",
                    )
                )

    print(f"    -> DGT cargados: {len(records)} registros")
    return records


def fetch_dgt_invive() -> list[RadarRecord]:
    print("[2/5] Descargando DGT Tramos INVIVE (zonas habituales de radar móvil)...")
    try:
        data = http_get(DGT_INVIVE_XML_URL, timeout=45)
    except Exception as e:
        print(f"    ! Aviso: no se pudo descargar DGT INVIVE ({e}).")
        return []

    root = ET.fromstring(data)
    ns = {"d": "http://datex2.eu/schema/1_0/1_0"}
    records: list[RadarRecord] = []

    for loc in root.findall(".//d:predefinedLocationSet/d:predefinedLocation", ns):
        loc_id = loc.attrib.get("id", "")
        linear = loc.find(".//d:tpeglinearLocation", ns)
        if linear is None:
            continue
        dir_el = linear.find("d:tpegDirection", ns)
        dir_raw = (dir_el.text or "").strip().lower() if dir_el is not None else "bothways"
        from_pt = linear.find("d:from", ns)
        to_pt = linear.find("d:to", ns)
        if from_pt is None or to_pt is None:
            continue

        f_lat_el = from_pt.find("d:pointCoordinates/d:latitude", ns)
        f_lon_el = from_pt.find("d:pointCoordinates/d:longitude", ns)
        t_lat_el = to_pt.find("d:pointCoordinates/d:latitude", ns)
        t_lon_el = to_pt.find("d:pointCoordinates/d:longitude", ns)
        if None in (f_lat_el, f_lon_el, t_lat_el, t_lon_el):
            continue
        try:
            f_lat, f_lon = float(f_lat_el.text), float(f_lon_el.text)
            t_lat, t_lon = float(t_lat_el.text), float(t_lon_el.text)
        except (TypeError, ValueError):
            continue
        if not (is_valid_iberia_coord(f_lat, f_lon) and is_valid_iberia_coord(t_lat, t_lon)):
            continue

        road = ""
        for name_node in from_pt.findall("d:name", ns):
            desc_type = name_node.find("d:tpegDescriptorType", ns)
            desc_val = name_node.find("d:descriptor/d:value", ns)
            if desc_type is not None and desc_type.text == "linkName" and desc_val is not None:
                road = clean_str(desc_val.text)
                break

        seg_len = haversine_m(f_lat, f_lon, t_lat, t_lon)
        brg_fwd = round(bearing_deg(f_lat, f_lon, t_lat, t_lon), 1)
        is_both = "both" in dir_raw or dir_raw == "unknown"

        # Entry point at `from` heading towards `to`
        records.append(
            RadarRecord(
                external_id=f"dgt:invive:{loc_id}:a",
                country="ES",
                type="MOBILE_ZONE",
                lat=round(f_lat, 6),
                lon=round(f_lon, 6),
                speed_limit_kmh=0,
                direction_type="ONE_WAY",
                bearing_deg=brg_fwd,
                section_pair_id="",
                road_name=road,
                km_point="",
                source="DGT",
            )
        )
        # For bidirectional segments > 1.5 km, also place an entry marker at `to` heading towards `from`
        if is_both and seg_len >= 1500.0:
            brg_rev = round(bearing_deg(t_lat, t_lon, f_lat, f_lon), 1)
            records.append(
                RadarRecord(
                    external_id=f"dgt:invive:{loc_id}:b",
                    country="ES",
                    type="MOBILE_ZONE",
                    lat=round(t_lat, 6),
                    lon=round(t_lon, 6),
                    speed_limit_kmh=0,
                    direction_type="ONE_WAY",
                    bearing_deg=brg_rev,
                    section_pair_id="",
                    road_name=road,
                    km_point="",
                    source="DGT",
                )
            )

    print(f"    -> DGT INVIVE cargados: {len(records)} puntos de entrada")
    return records


def fetch_sct_catalunya() -> list[RadarRecord]:
    print("[3/5] Descargando SCT Cataluña (radars.txt)...")
    try:
        raw = http_get(SCT_TXT_URL, timeout=20).decode("latin-1", errors="replace")
    except Exception as e:
        print(f"    ! Aviso: no se pudo descargar SCT ({e}), se cubrirá vía OSM.")
        return []

    records: list[RadarRecord] = []
    idx = 0
    for line in raw.splitlines():
        line = line.strip()
        if not line or line.startswith("(") or line.lower().startswith("via"):
            continue
        parts = re.split(r"\s+", line)
        if len(parts) < 5:
            continue
        road = clean_str(parts[0])
        pk = clean_str(parts[1].replace(",", "."))
        speed = parse_speed(parts[2])
        try:
            x = float(parts[3].replace(",", "."))
            y = float(parts[4].replace(",", "."))
        except ValueError:
            continue
        # Sanity check UTM 31N Cataluña
        if not (250000 <= x <= 550000 and 4450000 <= y <= 4780000):
            continue
        lat, lon = utm31n_to_wgs84(x, y)
        if not is_valid_iberia_coord(lat, lon):
            continue
        idx += 1
        records.append(
            RadarRecord(
                external_id=f"sct:{road}:{pk}:{idx}",
                country="ES",
                type="FIXED",
                lat=round(lat, 6),
                lon=round(lon, 6),
                speed_limit_kmh=speed,
                direction_type="ALL",
                bearing_deg=None,
                section_pair_id="",
                road_name=road,
                km_point=pk,
                source="SCT",
            )
        )

    print(f"    -> SCT Cataluña cargados: {len(records)} registros")
    return records


def query_overpass(ql: str) -> dict:
    payload = urllib.parse.urlencode({"data": ql}).encode("utf-8")
    last_err: Optional[Exception] = None
    for endpoint in OVERPASS_URLS:
        for attempt in range(2):
            try:
                raw = http_get(endpoint, data=payload, timeout=120)
                return json.loads(raw.decode("utf-8"))
            except Exception as e:
                last_err = e
                print(f"    ! Reintentando Overpass ({endpoint}): {e}")
                time.sleep(3)
    raise RuntimeError(f"Error consultando Overpass API: {last_err}")


def fetch_osm_country(iso_code: str, step_label: str) -> list[RadarRecord]:
    print(f"{step_label} Consultando OpenStreetMap ({iso_code}) vía Overpass...")
    ql = f"""
[out:json][timeout:90];
area["ISO3166-1"="{iso_code}"]["admin_level"="2"]->.a;
(
  node["highway"="speed_camera"](area.a);
  node["enforcement"~"traffic_signals|red_light|seatbelt|seat_belt|mobile_phone|phone"](area.a);
  node["highway"="traffic_signals"]["enforcement"="yes"](area.a);
  node["man_made"="surveillance"]["surveillance:zone"="traffic"]["description"~"cintur|seatbelt|seat_belt|teléfono|telefono",i](area.a);
  node["man_made"="surveillance"]["surveillance:zone"="traffic"]["surveillance:type"="ALPR"]["operator"~"DGT|Dirección General de Tráfico",i](area.a);
  relation["type"="enforcement"]["enforcement"~"maxspeed|average_speed|traffic_signals|red_light|seatbelt|seat_belt|mobile_phone|phone"](area.a);
);
out body;
>;
out skel qt;
"""
    data = query_overpass(ql)
    elements = data.get("elements", [])

    nodes_by_id: dict[int, dict] = {}
    relations: list[dict] = []
    for el in elements:
        if el.get("type") == "node":
            nodes_by_id[el["id"]] = el
        elif el.get("type") == "relation":
            relations.append(el)

    records: list[RadarRecord] = []
    consumed_device_nodes: set[int] = set()

    # 1. Process enforcement relations first (they give exact from->device->to bearing and section pairs)
    for rel in relations:
        rel_id = rel["id"]
        tags = rel.get("tags", {})
        enf = tags.get("enforcement", "")
        speed = parse_speed(tags.get("maxspeed"))
        members = rel.get("members", [])

        from_nodes = [nodes_by_id[m["ref"]] for m in members if m.get("type") == "node" and m.get("role") == "from" and m["ref"] in nodes_by_id]
        to_nodes = [nodes_by_id[m["ref"]] for m in members if m.get("type") == "node" and m.get("role") == "to" and m["ref"] in nodes_by_id]
        device_nodes = [nodes_by_id[m["ref"]] for m in members if m.get("type") == "node" and m.get("role") == "device" and m["ref"] in nodes_by_id]

        if enf == "average_speed":
            start_node = from_nodes[0] if from_nodes else (device_nodes[0] if len(device_nodes) >= 2 else None)
            end_node = to_nodes[0] if to_nodes else (device_nodes[-1] if len(device_nodes) >= 2 else None)
            if start_node and end_node and start_node["id"] != end_node["id"]:
                for dn in device_nodes:
                    consumed_device_nodes.add(dn["id"])
                s_lat, s_lon = start_node["lat"], start_node["lon"]
                e_lat, e_lon = end_node["lat"], end_node["lon"]
                if not (is_valid_iberia_coord(s_lat, s_lon) and is_valid_iberia_coord(e_lat, e_lon)):
                    continue
                if speed == 0:
                    speed = parse_speed(start_node.get("tags", {}).get("maxspeed"))
                brg = round(bearing_deg(s_lat, s_lon, e_lat, e_lon), 1)
                pair_id = f"osm_sec_{rel_id}"
                road = clean_str(tags.get("ref") or tags.get("name"))
                records.append(
                    RadarRecord(
                        external_id=f"osm:rel_start:{rel_id}",
                        country=iso_code,
                        type="SECTION_START",
                        lat=round(s_lat, 6),
                        lon=round(s_lon, 6),
                        speed_limit_kmh=speed,
                        direction_type="ONE_WAY",
                        bearing_deg=brg,
                        section_pair_id=pair_id,
                        road_name=road,
                        km_point="",
                        source="OSM",
                    )
                )
                records.append(
                    RadarRecord(
                        external_id=f"osm:rel_end:{rel_id}",
                        country=iso_code,
                        type="SECTION_END",
                        lat=round(e_lat, 6),
                        lon=round(e_lon, 6),
                        speed_limit_kmh=speed,
                        direction_type="ONE_WAY",
                        bearing_deg=brg,
                        section_pair_id=pair_id,
                        road_name=road,
                        km_point="",
                        source="OSM",
                    )
                )
            continue

        # Point enforcement (maxspeed / traffic_signals / red_light)
        target_node = device_nodes[0] if device_nodes else (from_nodes[0] if from_nodes else None)
        if not target_node:
            continue
        t_lat, t_lon = target_node["lat"], target_node["lon"]
        if not is_valid_iberia_coord(t_lat, t_lon):
            continue
        consumed_device_nodes.add(target_node["id"])

        node_tags = target_node.get("tags", {})
        if speed == 0:
            speed = parse_speed(node_tags.get("maxspeed"))

        dir_type, brg = "ALL", None
        if from_nodes and to_nodes:
            f_n, t_n = from_nodes[0], to_nodes[0]
            if haversine_m(f_n["lat"], f_n["lon"], t_n["lat"], t_n["lon"]) > 3.0:
                dir_type = "ONE_WAY"
                brg = round(bearing_deg(f_n["lat"], f_n["lon"], t_n["lat"], t_n["lon"]), 1)
        elif from_nodes and device_nodes and from_nodes[0]["id"] != device_nodes[0]["id"]:
            f_n, d_n = from_nodes[0], device_nodes[0]
            if haversine_m(f_n["lat"], f_n["lon"], d_n["lat"], d_n["lon"]) > 3.0:
                dir_type = "ONE_WAY"
                brg = round(bearing_deg(f_n["lat"], f_n["lon"], d_n["lat"], d_n["lon"]), 1)
        if brg is None:
            dir_type, brg = parse_osm_direction(tags.get("direction") or node_tags.get("direction"))

        if ("seatbelt" in enf or "seat_belt" in enf or "phone" in enf):
            rtype = "SEATBELT_PHONE"
        elif ("traffic_signals" in enf or "red_light" in enf):
            rtype = "RED_LIGHT"
        else:
            rtype = "FIXED"
        road = clean_str(tags.get("ref") or node_tags.get("ref") or tags.get("name") or node_tags.get("name"))
        records.append(
            RadarRecord(
                external_id=f"osm:rel:{rel_id}",
                country=iso_code,
                type=rtype,
                lat=round(t_lat, 6),
                lon=round(t_lon, 6),
                speed_limit_kmh=speed,
                direction_type=dir_type,
                bearing_deg=brg,
                section_pair_id="",
                road_name=road,
                km_point="",
                source="OSM",
            )
        )

    # 2. Standalone OSM nodes
    for nid, node in nodes_by_id.items():
        if nid in consumed_device_nodes:
            continue
        tags = node.get("tags", {})
        if not tags:
            continue
        is_cam = tags.get("highway") == "speed_camera"
        enf = tags.get("enforcement", "").lower()
        desc_all = f"{tags.get('description', '')} {tags.get('name', '')} {tags.get('note', '')}".lower()
        op = tags.get("operator", "").lower()
        is_red = ("traffic_signals" in enf or "red_light" in enf) or (
            tags.get("highway") == "traffic_signals" and enf == "yes"
        )
        is_seatbelt = (
            any(k in enf for k in ("seatbelt", "seat_belt", "phone"))
            or (
                tags.get("man_made") == "surveillance"
                and tags.get("surveillance:zone") == "traffic"
                and (
                    any(k in desc_all for k in ("cintur", "seatbelt", "seat_belt", "teléfono", "telefono"))
                    or (tags.get("surveillance:type") == "ALPR" and ("dgt" in op or "tráfico" in op or "trafico" in op))
                )
            )
        )
        if not (is_cam or is_red or is_seatbelt):
            continue
        lat, lon = node["lat"], node["lon"]
        if not is_valid_iberia_coord(lat, lon):
            continue

        if is_seatbelt:
            rtype = "SEATBELT_PHONE"
        elif is_red and not is_cam:
            rtype = "RED_LIGHT"
        else:
            rtype = "FIXED"
        speed = parse_speed(tags.get("maxspeed"))
        dir_type, brg = parse_osm_direction(tags.get("direction"))
        road = clean_str(tags.get("ref") or tags.get("name") or tags.get("addr:street"))
        records.append(
            RadarRecord(
                external_id=f"osm:node:{nid}",
                country=iso_code,
                type=rtype,
                lat=round(lat, 6),
                lon=round(lon, 6),
                speed_limit_kmh=speed,
                direction_type=dir_type,
                bearing_deg=brg,
                section_pair_id="",
                road_name=road,
                km_point="",
                source="OSM",
            )
        )

    print(f"    -> OSM {iso_code} cargados: {len(records)} registros")
    return records


def merge_and_deduplicate(
    official: list[RadarRecord],
    osm: list[RadarRecord],
) -> list[RadarRecord]:
    """
    Mantiene fuentes oficiales (DGT/SCT), las enriquece con velocidad/rumbo de OSM si hay
    un nodo OSM cercano (<75m), y añade el resto de radares OSM deduplicados (<45m).
    """
    cell_size = 0.002  # ~220m

    def cell_key(lat: float, lon: float) -> tuple[int, int]:
        return (int(math.floor(lat / cell_size)), int(math.floor(lon / cell_size)))

    def nearby(grid: dict[tuple[int, int], list[RadarRecord]], lat: float, lon: float) -> list[RadarRecord]:
        cx, cy = cell_key(lat, lon)
        out: list[RadarRecord] = []
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                out.extend(grid.get((cx + dx, cy + dy), ()))
        return out

    kept: list[RadarRecord] = []
    grid: dict[tuple[int, int], list[RadarRecord]] = {}

    def add_record(r: RadarRecord) -> None:
        kept.append(r)
        grid.setdefault(cell_key(r.lat, r.lon), []).append(r)

    # First insert official records (deduplicating DGT vs SCT if overlapping <50m; INVIVE mobile zones <250m same dir)
    for r in official:
        dup = False
        for existing in nearby(grid, r.lat, r.lon):
            if existing.type != r.type:
                continue
            dist = haversine_m(existing.lat, existing.lon, r.lat, r.lon)
            max_dup = 250.0 if r.type == "MOBILE_ZONE" else 50.0
            if dist <= max_dup:
                if (
                    existing.bearing_deg is not None
                    and r.bearing_deg is not None
                    and angle_diff_deg(existing.bearing_deg, r.bearing_deg) > 90.0
                ):
                    continue
                if existing.speed_limit_kmh == 0 and r.speed_limit_kmh > 0:
                    existing.speed_limit_kmh = r.speed_limit_kmh
                if not existing.road_name and r.road_name:
                    existing.road_name = r.road_name
                if not existing.km_point and r.km_point:
                    existing.km_point = r.km_point
                dup = True
                break
        if not dup:
            add_record(r)

    # Now process OSM records: enrich official if close, otherwise keep if not duplicate
    # Keep section pairs intact by tracking skipped pair IDs
    skipped_section_pairs: set[str] = set()
    for r in osm:
        if r.type == "SECTION_START":
            for existing in nearby(grid, r.lat, r.lon):
                if existing.type == "SECTION_START" and haversine_m(existing.lat, existing.lon, r.lat, r.lon) <= 120.0:
                    if existing.speed_limit_kmh == 0 and r.speed_limit_kmh > 0:
                        existing.speed_limit_kmh = r.speed_limit_kmh
                    skipped_section_pairs.add(r.section_pair_id)
                    break

    for r in osm:
        if r.section_pair_id and r.section_pair_id in skipped_section_pairs:
            # Also copy speed to matching SECTION_END if found
            if r.type == "SECTION_END" and r.speed_limit_kmh > 0:
                for existing in nearby(grid, r.lat, r.lon):
                    if existing.type == "SECTION_END" and haversine_m(existing.lat, existing.lon, r.lat, r.lon) <= 150.0:
                        if existing.speed_limit_kmh == 0:
                            existing.speed_limit_kmh = r.speed_limit_kmh
                        break
            continue

        matched = False
        for existing in nearby(grid, r.lat, r.lon):
            if existing.type != r.type:
                continue
            dist = haversine_m(existing.lat, existing.lon, r.lat, r.lon)
            threshold = 75.0 if existing.source in ("DGT", "SCT") else 45.0
            if dist <= threshold:
                # If both have known opposite directions, keep both (dual carriageway opposite directions)
                if (
                    existing.bearing_deg is not None
                    and r.bearing_deg is not None
                    and angle_diff_deg(existing.bearing_deg, r.bearing_deg) > 100.0
                ):
                    continue
                if existing.speed_limit_kmh == 0 and r.speed_limit_kmh > 0:
                    existing.speed_limit_kmh = r.speed_limit_kmh
                if existing.bearing_deg is None and r.bearing_deg is not None:
                    existing.direction_type = r.direction_type
                    existing.bearing_deg = r.bearing_deg
                if not existing.road_name and r.road_name:
                    existing.road_name = r.road_name
                matched = True
                break

        if not matched:
            add_record(r)

    # Propagate speed limit between SECTION_START and SECTION_END of same pair
    pair_speeds: dict[str, int] = {}
    for r in kept:
        if r.section_pair_id and r.speed_limit_kmh > 0:
            pair_speeds[r.section_pair_id] = r.speed_limit_kmh
    for r in kept:
        if r.section_pair_id and r.speed_limit_kmh == 0 and r.section_pair_id in pair_speeds:
            r.speed_limit_kmh = pair_speeds[r.section_pair_id]

    return kept


def write_seed_csv_gz(records: list[RadarRecord], out_path: str) -> None:
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    buf = io.StringIO()
    writer = csv.writer(buf, lineterminator="\n")
    writer.writerow([
        "external_id",
        "country",
        "type",
        "lat",
        "lon",
        "speed_limit_kmh",
        "direction_type",
        "bearing_deg",
        "section_pair_id",
        "road_name",
        "km_point",
        "source",
    ])
    for r in records:
        writer.writerow([
            r.external_id,
            r.country,
            r.type,
            f"{r.lat:.6f}",
            f"{r.lon:.6f}",
            r.speed_limit_kmh,
            r.direction_type,
            "" if r.bearing_deg is None else f"{r.bearing_deg:.1f}",
            r.section_pair_id,
            r.road_name,
            r.km_point,
            r.source,
        ])

    with gzip.open(out_path, "wb", compresslevel=9) as f:
        f.write(buf.getvalue().encode("utf-8"))

    size_kb = os.path.getsize(out_path) / 1024.0
    print(f"\nArchivo generado: {out_path} ({size_kb:.1f} KB comprimido)")


def load_local_dgt_seatbelt_csv(project_root: str) -> list[RadarRecord]:
    csv_path = os.path.join(project_root, "tools", "dgt_seatbelt_cameras.csv")
    if not os.path.exists(csv_path):
        return []
    records: list[RadarRecord] = []
    with open(csv_path, "r", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            try:
                lat = float(row["lat"])
                lon = float(row["lon"])
            except (KeyError, ValueError):
                continue
            if not is_valid_iberia_coord(lat, lon):
                continue
            brg_raw = (row.get("bearing_deg") or "").strip()
            brg = float(brg_raw) if brg_raw else None
            records.append(
                RadarRecord(
                    external_id=row["external_id"].strip(),
                    country=(row.get("country") or "ES").strip(),
                    type="SEATBELT_PHONE",
                    lat=round(lat, 6),
                    lon=round(lon, 6),
                    speed_limit_kmh=int(row.get("speed_limit_kmh") or 0),
                    direction_type=(row.get("direction_type") or ("ONE_WAY" if brg is not None else "ALL")).strip(),
                    bearing_deg=brg,
                    section_pair_id="",
                    road_name=clean_str(row.get("road_name")),
                    km_point=clean_str(row.get("km_point")),
                    source="DGT",
                )
            )
    print(f"[+] Cámaras DGT cinturón/móvil cargadas (IGN/DGT): {len(records)} registros")
    return records


def main() -> int:
    script_dir = os.path.dirname(os.path.abspath(__file__))
    project_root = os.path.dirname(script_dir)
    out_path = os.path.join(project_root, "app", "src", "main", "assets", "radars_seed.csv.gz")

    dgt = fetch_dgt()
    invive = fetch_dgt_invive()
    seatbelt_dgt = load_local_dgt_seatbelt_csv(project_root)
    sct = fetch_sct_catalunya()
    osm_es = fetch_osm_country("ES", "[4/5]")
    osm_pt = fetch_osm_country("PT", "[5/5]")

    merged = merge_and_deduplicate(dgt + invive + seatbelt_dgt + sct, osm_es + osm_pt)
    write_seed_csv_gz(merged, out_path)

    by_country = Counter(r.country for r in merged)
    by_type = Counter(r.type for r in merged)
    by_source = Counter(r.source for r in merged)
    with_speed = sum(1 for r in merged if r.speed_limit_kmh > 0)
    with_dir = sum(1 for r in merged if r.bearing_deg is not None)

    print(f"Total radares únicos: {len(merged)}")
    print(f"  Por país:   {dict(by_country)}")
    print(f"  Por tipo:   {dict(by_type)}")
    print(f"  Por fuente: {dict(by_source)}")
    print(f"  Con límite de velocidad: {with_speed} ({100.0 * with_speed / max(1, len(merged)):.1f}%)")
    print(f"  Con rumbo (bearing):     {with_dir} ({100.0 * with_dir / max(1, len(merged)):.1f}%)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
