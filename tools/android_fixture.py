"""Tạo dữ liệu kiểm thử cho bản Android: dòng OCR của ảnh mẫu + kết quả lõi Python (tooltip, phân tích, bộ lọc trade).
Kiểm thử JVM của bản Android chạy cùng dòng OCR qua mã Kotlin và so kết quả với file này.
Chạy: cd poe_tv && python ../tools/android_fixture.py ../couchsubs-patch-android/test/resources/poetv/fixture.json"""
import json, os, sys, time
import cv2
from poe_tv import data, ocr, parse, query, sockets, tooltip
from poe_tv.serve import filter_lines, price_lines
from poe_tv import pick


def pick_cases(it, game):
    """Bảng chọn dòng + bộ lọc dựng từ vài lựa chọn (mặc định, chọn nhanh, bỏ/sửa dòng) ở 3 chế độ."""
    out = []
    for mode in (dict(), dict(all_lines=True), dict(strict=True, by_base=True)):
        qa, _ = query.build(it, status="securable", game=game, **mode)
        pn = pick.panel(it, game, auto_q=qa, **mode)
        if pn is None:
            return out
        assert pick.build(it, pn)[0] == qa, "lựa chọn mặc định phải ra đúng bộ lọc tự tra"
        sels = [{}, pick.preset(pn, "all"), pick.preset(pn, "none"), pick.preset(pn, "main")]
        grp = next((r for r in pn["rows"] if r["groups"] and r["enabled"] and r["on"]), None)
        one = next((r for r in pn["rows"] if not r["groups"] and r["enabled"] and r["raw"] is not None
                    and r["section"] in ("explicit", "gear")), None)
        custom = {"on": {}, "edit": {}, "need": None}
        if grp:
            custom["on"][grp["key"]] = False
        if one:
            custom["on"][one["key"]] = True
            custom["edit"][one["key"]] = pick.show_min(pn, one) + 5
        sels.append(custom)
        sels.append({**custom, "need": 1})
        if it.white:
            sels.append({"on": {"sockets": False, "g_ar": True}, "edit": {"quality": 20, "ilvl": 75}})
        sels.append({"on": {"base": True}, "edit": {r["key"]: 7 for r in pn["rows"] if r["groups"] and r["on"]}})
        builds = []
        for sel in sels:
            q, summ = pick.build(it, pn, sel)
            builds.append({"sel": {"on": sel.get("on") or {}, "edit": sel.get("edit") or {}, "need": sel.get("need")},
                           "query": q, "summary": summ})
        out.append({"mode": {"strict": bool(mode.get("strict")), "by_base": bool(mode.get("by_base")),
                             "all_lines": bool(mode.get("all_lines"))},
                    "rows": [{"key": r["key"], "section": r["section"], "text": r["text"], "on": r["on"],
                              "enabled": r["enabled"], "tag": r["tag"], "show_min": pick.show_min(pn, r)} for r in pn["rows"]],
                    "slots": pn["slots"], "n_explicit": pn["n_explicit"], "need": pn["need"], "m0": pn["m0"],
                    "builds": builds})
    return out


import re
import os
import sys as _sys
import numpy as np
D = data.load("poe1")
cases = []
# ảnh mẫu: (tên, game, đường dẫn). Ảnh PoE2 là ảnh chụp TV của người dùng, không đưa vào kho; chỉ lưu dòng OCR (đã bỏ tên
# nhân vật). Truyền đường dẫn ảnh đó ở tham số thứ 2 (không có thì dùng lại dòng OCR của ca đó trong fixture cũ).
SAMPLES = [("foe_thread", "poe1", "mau/foe_thread.jpg"), ("vortex_call", "poe1", "mau/vortex_call.jpg"),
           ("wildslash", "poe1", "mau/wildslash.jpg")]
# poe2_abyss_tab: ảnh TV 26/12/2026, Preserved Collarbone ở tab Abyss (tab stash đặc biệt: đáy chỉ có "Unstack", "Bulk Move"…)
for i, nm in enumerate(["poe2_vertex", "poe2_gloves", "poe2_belt", "poe2_abyss_tab"]):
    SAMPLES.append((nm, "poe2", _sys.argv[2 + i] if len(_sys.argv) > 2 + i else None))
_OLD = json.load(open(_sys.argv[1], encoding="utf-8")) if os.path.exists(_sys.argv[1]) else {}
OLD = {c["name"]: c for c in _OLD.get("cases", []) + _OLD.get("board_cases", [])}
PRIVATE_NAMES = {"wild", "wlld", "qimah", "qimal"}          # tên nhân vật trên ảnh TV (OCR có thể đọc sai) và dòng cấp độ
def private(text):
    k = re.sub(r"[^a-z0-9]", "", text.lower())
    return k in PRIVATE_NAMES or re.fullmatch(r"lvl\d+", k) is not None


def sample_lines(name, path):
    """Dòng OCR của ảnh mẫu; không có ảnh hoặc không chạy được OCR thì lấy dòng đã lưu của ca đó trong fixture cũ."""
    if path and os.path.exists(path):
        try:
            img = cv2.imread(path)
            H, W = img.shape[:2]
            return W, H, [l for l in ocr.read_fast(img) if not private(l.text)]
        except ImportError:
            pass
    o = OLD[name]
    return o["width"], o["height"], [ocr.Line(text=l["text"], x0=l["x0"], y0=l["y0"], x1=l["x1"], y1=l["y1"], conf=1.0)
                                     for l in o["lines"]]


def _T(text, y, cx=960.0, h=30.0):
    """Dòng dựng sẵn căn giữa tại cx (tooltip căn giữa), rộng 14 điểm ảnh mỗi ký tự."""
    w = 14.0 * len(text)
    return ocr.Line(text=text, x0=cx - w / 2, y0=float(y), x1=cx + w / 2, y1=float(y) + h, conf=0.95)


def _tooltip(header, secs, hint="Price Check"):
    """Tooltip gem PoE2 dựng sẵn trên khung 1920x1080: tiêu đề, các khối cách nhau; khối danh sách ("... Skills",
    "... Combinations") cách xa hơn (khoảng icon/mô tả) như trên TV; dòng "Price Check" ở đáy để qua cổng túi đồ."""
    heads = [header] if isinstance(header, str) else header
    out = [_T(h, 150 + 40 * i) for i, h in enumerate(heads)]
    y = 150 + 40 * len(heads)
    for sec in secs:
        y += 160 if sec[0].endswith(("Skills", "Combinations")) else 20
        for t in sec:
            out.append(_T(t, y)); y += 36
    out.append(_T(hint, 1030, cx=300))
    return 1920, 1080, out


# 12/12/2026 (PoE2 1.0): tên trong danh sách của tooltip gem bị lấy làm tiêu đề ("Herald of Ash" thay cho Runeforged
# Blades → tra trade lỗi 400; Remnants of Kalguur không hiện ô giá)
SYNTH = [
    ("poe2_runeforged_blades", "poe2", _tooltip("Runeforged Blades", [
        ["Support", "Level: 1"], ["Supports Attacks, causing them to fire runic blades."],
        ["Supportable Skills", "Cyclone", "Herald of Ash", "Whirling Slash", "Shield Charge", "Rolling Slam"]])),
    ("poe2_remnants_of_kalguur", "poe2", _tooltip("Remnants of Kalguur", [
        ["Buff, Persistent, Remnant", "Level: 13", "Reservation: 30 Spirit"],
        ["Runeshape Combinations", "Mirror of Kalandra", "Perfect Chaos Orb x3", "Divine Orb", "Orb of Annulment"]])),
    # 13/12/2026: Beetlebite đổi base sang Threaded Shoes ở 1.0 (dữ liệu 0.5 ghi Velour Shoes) → app tưởng giày rare.
    # Cửa sổ mua bán của NPC: dòng gợi ý "Buy Item", "Compare".
    ("poe2_beetlebite_1_0", "poe2", _tooltip(["Beetlebite", "Threaded Shoes"], [
        ["Boots", "Evasion Rating: 74", "Energy Shield: 32"], ["Requires: Level 16, 25 Dex, 25 Int"],
        ["Grants Skill: Level 15 Beetle Swarm"],
        ["19% increased Movement Speed", "112% increased Evasion and Energy Shield", "Adds 5 to 13 Physical Damage to Attacks",
         "Aggravate Bleeding on Enemies when they Enter your Presence", "50% chance to Knock Back Bleeding Enemies"]],
        hint="Compare")),
    # 26/12/2026: dữ liệu 1.0. Tower Shield có danh mục riêng trên trade (armour.towershield); unique mới của 1.0
    ("poe2_tower_shield_1_0", "poe2", _tooltip(["Doom Aegis", "Ancestor Tower Shield"], [
        ["Shield", "Block chance: 26%", "Armour: 512"], ["Requires: Level 65, 100 Str"],
        ["+92 to maximum Life", "8% increased maximum Life", "+38% to Fire Resistance", "+35% to Cold Resistance"]])),
    ("poe2_caged_mammoth_1_0", "poe2", _tooltip(["Caged Mammoth", "Titan Mitts"], [
        ["Gloves", "Armour: 402"], ["Requires: Level 65, 100 Str"],
        ["20% increased Attack Speed", "+30% to Cold Resistance"]])),
    # 01/01/2027: dây chuyền trong cửa sổ Ritual: đáy không có "Manage Sockets", chỉ có "Reroll Favours", "Defer Mode"
    ("poe2_ritual_favours", "poe2", _tooltip(["Fellflight", "Stellar Amulet"], [
        ["Amulet"], ["Requires: Level 60"], ["+14 to all Attributes"], ["+20% to Chaos Resistance"]], hint="Reroll Favours")),
    # 01/01/2027: đồ trắng. "Exceptional" quality 14% → dư lỗ (3); quality 24% → không biết số lỗ
    ("poe2_white_exceptional", "poe2", _tooltip("Exceptional Elegant Crossbow", [
        ["Crossbow", "Quality: +14%", "Physical Damage: 27-127", "Critical Hit Chance: 8.50%", "Attacks per Second: 1.55",
         "Reload Time: 0.85"], ["Requires: Level 78, 89 Str, 89 Dex"], ["Bolts Pierce 1 additional Target"]], hint="Manage Sockets")),
    ("poe2_white_quality_24", "poe2", _tooltip("EXCEPTI0NAL WARLORD CUIRAS", [
        ["Body Armour", "Quality: +24%", "Armour: 712", "Item Level: 82"], ["Requires: Level 65, 121 Str"]], hint="Defer Mode")),
    ("poe2_white_superior_corrupted", "poe2", _tooltip("Superior Warlord Cuirass", [
        ["Body Armour", "Quality: +20%", "Armour: 690"], ["Requires: Level 65, 121 Str"], ["Corrupted"]])),
    ("poe2_white_ring", "poe2", _tooltip("Ruby Ring", [["Ring", "Item Level: 80"], ["+27% to Fire Resistance"]])),
]


def _hat(es, life, mana, es_pct, fire, light, cold, junk=()):
    """Mũ Horror Crown trên ảnh TV 01/01/2027, từng dòng ghi như ML Kit đọc. [junk]: ô chữ rác cùng hàng với dòng khác
    (số mờ của stash phía sau, mảnh nhãn "PREFIX", bậc mod): (chữ, dòng ở cạnh, hoành độ giữa)."""
    w, h, out = _tooltip(["Horror Crown", "Sorcerous Tiara"], [
        ["Helmet: Item Level 82", "Quality: +20%", es], ["Requires: Level 70, 99 Int"], ["5% increased maximum Mana"],
        [life + " to maximum Life", mana + " to maximum Mana", es_pct + " increased Energy Shield",
         fire + " to Fire Resistance", light + " to Lightning Resistance", cold + " to Cold Resistance"]],
        hint="Toggle Advanced Info  Navigate")
    for text, beside, cx in junk:
        y = next(l.y0 for l in out if beside in l.text)
        out.append(_T(text, y + 1, cx=cx))
    return w, h, out


# 01/01/2027 (bản 18): ô giá ghi "Máu ≥ 1022, K.NT ≥ 189", thiếu ES. ML Kit đọc dấu "+" thành "1", dấu "(" thành "1", "/"
# hoặc mất hẳn, "%" thành "9%"; dòng "Energy Shield: 198" dính chữ rác phía trước. Mọi ca phải ra đúng món này.
HAT = [
    ("poe2_hat_dung", _hat("Energy Shield: 198", "+136(120-139)", "+126(125-149)", "70(68-79)%", "+36(36-40)%", "+45(41-45)%",
                           "+30(26-30)%")),
    ("poe2_hat_cong_thanh_1", _hat("ENERGY SHIELD: 198", "1136(120-139)", "126(125-149)", "70(68-79)9%", "136(36-40)%", "45(41-45)%",
                                   "30(26-30)%", junk=[("0", "SHIELD: 198", 640), ("IX", "maximum Life", 640), ("T3", "maximum Life", 1290)])),
    ("poe2_hat_mat_ngoac", _hat("AENERCY SHIELD: 198", "136120-139)", "l126/125-149)", "7068-79)%", "3636-40)%", "+45(41 45)%",
                                "30126-30)9%")),
    ("poe2_hat_khong_khoang", _hat("SENERGY SHIELD: 198", "1136", "+126", "70%", "136%", "+45%", "30%")),
]
SYNTH += [(n, "poe2", t) for n, t in HAT]
# 01/01/2027: khung hình chỉ đọc được phần đầu tooltip → app tra giá mọi cái mũ ("Min: 1 aug", 100000 món). Phải đọc lại.
SYNTH.append(("poe2_hat_doc_thieu", "poe2", _tooltip(["Corpse Brow", "Ancestral Tiara"], [["Helmet", "Quality: +20%"]])))

ALL = [(name, game) + sample_lines(name, path) for name, game, path in SAMPLES] + [(n, g) + t for n, g, t in SYNTH]
for name, game, W, H, lines in ALL:
    D = data.load(game)
    img = np.zeros((H, W, 3), np.uint8)       # tooltip.find chỉ đọc kích thước ảnh (không đọc kỹ: fine=False)
    _orig = ocr.read_fast
    ocr.read_fast = lambda _img, det_max=1280, _l=lines: _l       # tìm tooltip trên đúng các dòng đã lọc
    tt = tooltip.find(img, D)
    ocr.read_fast = _orig
    key = lambda t: re.sub(r"[^A-Z]", "", t.upper())
    marks = [l.text for l in lines if l.y0 >= tooltip.UI_STRIP * H and tooltip.UI_MARKERS.search(key(l.text))]
    weak = any(l.y0 >= tooltip.UI_STRIP * H and tooltip.UI_WEAK.search(key(l.text)) for l in lines)
    titles = [l.text for l in lines if l.y1 <= tooltip.TITLE_STRIP * H and tooltip.UI_TITLE.search(key(l.text))]
    case = {"name": name, "game": game, "width": W, "height": H, "marks": marks, "weak": weak, "titles": titles,
            "lines": [{"text": l.text, "x0": l.x0, "y0": l.y0, "x1": l.x1, "y1": l.y1} for l in lines]}
    if tt:
        it = parse.parse(tt.header, tt.lines, D)
        it.sockets = sockets.of(it, img[:, :, 0], tt.box)           # ảnh đen: chỉ suy được từ chữ "Exceptional"
        q, notes = query.build(it, status="securable", game=game)
        case["expect"] = {"box": list(tt.box), "header": tt.header, "rarity": it.rarity, "name": it.name, "base": it.base,
                          "category": it.category, "title": it.title, "sockets": it.sockets, "unread": parse.unread(it),
                          "mods": [{"ref": m.ref, "values": m.values, "kind": m.kind} for m in it.mods],
                          "props": it.props, "query": q, "notes": notes,
                          "labels": query.labels(q, it), "filter_lines": filter_lines(query.labels(q, it))}
        qa, _ = query.build(it, status="securable", game=game, all_lines=True)
        qs, _ = query.build(it, status="securable", game=game, strict=True, by_base=True)
        case["expect"].update({"query_all": qa, "labels_all": query.labels(qa, it),
                               "filter_lines_all": filter_lines(query.labels(qa, it)), "query_strict_base": qs})
        case["expect"]["picks"] = pick_cases(it, game)
    cases.append(case)
assert [c["name"] for c in cases if c.get("expect", {}).get("unread")] == ["poe2_hat_doc_thieu"]
for c in cases:
    if c["name"] in dict(HAT):
        assert c["expect"]["labels"]["req"] == ["ES ≥ 178", "Máu ≥ 122", "K.NT ≥ 99"], (c["name"], c["expect"]["labels"])
        assert [m["values"] for m in c["expect"]["mods"]] == [[5], [136], [126], [70], [36], [45], [30]], c["name"]
        assert c["expect"]["notes"] == [], (c["name"], c["expect"]["notes"])
# kiểm riêng phần khớp: mod, tên món
D = data.load("poe1")
checks = []
for t in ["+85 to maximum Lfe", "12% increased Atack Speed", "+1 to Level of all Cold Spel Skill Gems", "+30% to Lightning Resistnce",
          "Adds 5 to 10 Physical Damage to Attack", "random words here today",
          "+85 to maximum Life", "+38% to Fire Resistance", "Adds 5 to 10 Physical Damage to Attacks", "+1 to Level of all Cold Spell Skill Gems",
          "10% increased Movement Speed", "+2O% to Cold Resistance", "12% increased Attack Speed"]:
    sm, sc = D.match_mod(parse.clean_numbers(t), None)
    checks.append({"game": "poe1", "line": t, "clean": parse.clean_numbers(t), "ref": sm.ref if sm else None, "score": sc,
                   "n": sm.n_values if sm else None, "eid": (sm.trade_ids or {}).get("explicit", [None])[0] if sm else None})
for cat in [None, "Gloves", "Bow", "Ring"]:
    for t in ["+12% to Global Critical Strike Multiplier", "Adds 10 to 20 Physical Damage", "15% increased Attack Speed", "+120 to Armour"]:
        sm, sc = D.match_mod(parse.clean_numbers(t), cat)
        checks.append({"game": "poe1", "cat": cat, "line": t, "clean": parse.clean_numbers(t), "ref": sm.ref if sm else None,
                       "score": sc, "n": sm.n_values if sm else None,
                       "eid": (sm.trade_ids or {}).get("explicit", [None])[0] if sm else None})
D2 = data.load("poe2")
for t in ["+38% to Fire Resistance", "+85 to maximum Life", "+1 to Level of all Spell Skills", "12% increased Atack Speed",
          "+30 to Spirit", "15% increased Critical Damage Bonus"]:
    sm, sc = D2.match_mod(parse.clean_numbers(t), None)
    checks.append({"game": "poe2", "line": t, "clean": parse.clean_numbers(t), "ref": sm.ref if sm else None, "score": sc,
                   "n": sm.n_values if sm else None, "eid": ((sm.trade_ids or {}).get("explicit") or [None])[0] if sm else None})
# dữ liệu 1.0: mã phải là bản explicit của đồ, không phải bản sanctum/trong map (nhóm trivial-merge, only-type)
for cat, t in [("Body Armour", "8% increased maximum Life"), ("Helmet", "8% increased maximum Energy Shield"),
               ("Ring", "15% increased Armour"), ("Body Armour", "15% increased Armour"), ("Body Armour", "+30 to Spirit"),
               ("Amulet", "+30 to Spirit"), ("Two Hand Sword", "12% increased Attack Speed"), ("Gloves", "12% increased Attack Speed")]:
    sm, sc = D2.match_mod(parse.clean_numbers(t), cat)
    checks.append({"game": "poe2", "cat": cat, "line": t, "clean": parse.clean_numbers(t), "ref": sm.ref if sm else None,
                   "score": sc, "n": sm.n_values if sm else None,
                   "eid": ((sm.trade_ids or {}).get("explicit") or [None])[0] if sm else None})
UNSURE = {"As(41-45)% to Lightning Resistance", "As41-45)% to Lightning Resistance", "4S(41-45)% to Lightning Resistance",
          "z0(68-79)% increased Armour", "3303-39) to maximum Mana"}
# khoảng giá trị "(120-139)" dùng để soát số phía trước; số đúng hoặc không chắc thì giữ nguyên
for t, want in [("1136(120-139) to maximum Life", "136 TO MAXIMUM LIFE"), ("+136(120-139) to maximum Life", "+136 TO MAXIMUM LIFE"),
                ("136 (120-139) to maximum Life", "136 TO MAXIMUM LIFE"), ("136120-139) to maximum Life", "136 TO MAXIMUM LIFE"),
                ("30126-30)% to Cold Resistance", "30% TO COLD RESISTANCE"), ("70168-79)9% increased Armour", "70% INCREASED ARMOUR"),
                ("36/36-40)% to Fire Resistance", "36% TO FIRE RESISTANCE"), ("36(36 40)% to Fire Resistance", "36% TO FIRE RESISTANCE"),
                ("45(41-45)2% to Lightning Resistance", "45% TO LIGHTNING RESISTANCE"),
                ("Adds 15(4-6) to 13(11-16) Physical Damage", "ADDS 5 TO 13 PHYSICAL DAMAGE"),
                ("8.3(7.5-9)% increased maximum Life", "8.3% INCREASED MAXIMUM LIFE"),
                # ngoài khoảng mà bỏ số 1 vẫn không khớp (đồ tăng theo quality): giữ nguyên
                ("112(80-91)% increased Armour", "112% INCREASED ARMOUR"), ("15(4-9)% increased Armour", "5% INCREASED ARMOUR"),
                ("105(68-79)% increased Armour", "105% INCREASED ARMOUR"),
                # số phía trước đọc hỏng thành chữ: không được lấy số của khoảng làm giá trị
                ("As(41-45)% to Lightning Resistance", "AS% TO LIGHTNING RESISTANCE"),
                ("As41-45)% to Lightning Resistance", "AS41-45)% TO LIGHTNING RESISTANCE"),
                ("4S(41-45)% to Lightning Resistance", "4S% TO LIGHTNING RESISTANCE"),
                ("z0(68-79)% increased Armour", "Z0% INCREASED ARMOUR"), ("3303-39) to maximum Mana", "3303-39) TO MAXIMUM MANA"),
                ("36(36-40)% T0 Fire Resistance", "36% TO FIRE RESISTANCE"),
                # không phải khoảng giá trị
                ("Physical Damage: 27-127", "PHYSICAL DAMAGE: 27-127"), ("+136 to maximum Life", "+136 TO MAXIMUM LIFE")]:
    got, sure = parse.read_numbers(t)
    assert got == want and sure == (t not in UNSURE), (t, got, want, sure)
    sm, sc = D2.match_mod(got, None)
    checks.append({"game": "poe2", "line": t, "clean": got, "sure": sure, "ref": sm.ref if sm else None, "score": sc,
                   "n": sm.n_values if sm else None, "eid": ((sm.trade_ids or {}).get("explicit") or [None])[0] if sm else None})
names = []
for t in ["Heavy Bel", "Vortex Cal", "Sapphire Rng", "Chaos Orh",
          "Heavy Belt", "Vortex Call", "HEAVY BELI", "Chaos Orb", "Sapphire Ring", "Vaal Regalia"]:
    b = D.find_base(t); u = D.find_unique(t); o = D.find_other(t); g = D.find_gem(t)
    bi = D.find_base_in(t)
    names.append({"text": t, "base": b["name"] if b else None, "unique": u["name"] if u else None,
                  "other": o[0] if o else None, "gem": g, "base_in": bi["name"] if bi else None})
for t in ["Heavy Belt of the Whale", "Sapphire Ring of Fire", "Chain: hello"]:
    bi = D.find_base_in(t)
    names.append({"text": t, "base": None, "unique": None, "other": None, "gem": None, "base_in": bi["name"] if bi else None, "only_in": True})

# ca dựng sẵn dòng (không cần ảnh): cluster jewel (dòng enchant, notable, dòng phụ) và jewel thường không có dòng chính
from poe_tv.serve import note_lines
def _L(text, y, x0=200.0):
    return ocr.Line(text=text, x0=x0, y0=float(y), x1=x0 + 20.0 * len(text), y1=float(y) + 34, conf=0.95)
def _synth(header, secs):
    lines, y = [], 600
    for h in header:
        lines.append(_L(h, y)); y += 40
    for sec in secs:
        y += 30
        for t in sec:
            lines.append(_L(t, y)); y += 40
    return lines
PARSE_SAMPLES = [
    ("cluster_large", "poe1", ["SPIRIT SPLINTER", "LARGE CLUSTER JEWEL"], [["REQUIRES LEVEL 54"],
     ["ADDS 9 PASSIVE SKILLS", "2 ADDED PASSIVE SKILLS ARE JEWEL SOCKETS",
      "ADDED SMALL PASSIVE SKILLS GRANT: 12% INCREASED LIGHTNING DAMAGE"],
     ["ADDED SMALL PASSIVE SKILLS ALSO GRANT: +14 TO EVASION",
      "ADDED SMALL PASSIVE SKILLS ALSO GRANT: 5% INCREASED MANA REGENERATION RATE",
      "ADDED SMALL PASSIVE SKILLS ALSO GRANT: +3 TO STRENGTH", "1 ADDED PASSIVE SKILL IS PRISMATIC HEART"],
     ["PLACE INTO AN ALLOCATED LARGE JEWEL SOCKET ON THE PASSIVE SKILL TREE."]]),
    ("jewel_no_main", "poe1", ["GLOOM SPARK", "COBALT JEWEL"], [["15% INCREASED FIRE DAMAGE", "12% INCREASED DAMAGE WITH BOWS",
      "+16 TO DEXTERITY", "6% INCREASED MANA REGENERATION RATE"], ["PLACE INTO AN ALLOCATED JEWEL SOCKET ON THE PASSIVE SKILL TREE."]]),
]
parse_cases = []
for name, game, header, secs in PARSE_SAMPLES:
    D = data.load(game)
    lines = _synth(header, secs)
    it = parse.parse(header, lines, D)
    q, notes = query.build(it, status="securable", game=game)
    qa, notes_a = query.build(it, status="securable", game=game, all_lines=True)
    parse_cases.append({"name": name, "game": game, "header": header,
                        "lines": [{"text": l.text, "x0": l.x0, "y0": l.y0, "x1": l.x1, "y1": l.y1} for l in lines],
                        "expect": {"rarity": it.rarity, "base": it.base, "category": it.category,
                                   "mods": [{"ref": m.ref, "values": m.values, "kind": m.kind} for m in it.mods],
                                   "query": q, "notes": notes, "note_lines": note_lines(notes),
                                   "labels": query.labels(q, it), "filter_lines": filter_lines(query.labels(q, it)),
                                   "query_all": qa, "filter_lines_all": filter_lines(query.labels(qa, it)),
                                   "picks": pick_cases(it, game)}})

# ô giá: giá ước tính, khoảng, độ tin cậy (tỉ giá giả định), giá phổ biến khi không có tỉ giá
L = lambda pairs: [{"amount": a, "currency": c} for a, c in pairs]
LAB = {"req": ["Giáp ≥ 530"], "count": ["K.NT ≥ 67", "Rarity ≥ 16%", "Lightning atk ≥ 21"], "need": 2, "of": 3}
price_cases = []
for title, total, ls, notes, lab, rates, game in [
    ("Utility Belt", 185, L([(3, "divine"), (4, "divine"), (5, "divine"), (6, "divine"), (6, "divine"), (6, "divine"),
                             (7, "divine"), (8, "divine"), (10, "divine"), (12, "divine")]), [],
     {"req": [], "count": ["Máu ≥ 94", "K.NT ≥ 95", "K.Chaos ≥ 16"], "need": 2, "of": 3},
     {"exalted": 1.0, "divine": 300.0}, "poe2"),
    ("Detailed Mitts", 4, L([(1, "exalted"), (80, "exalted"), (150, "exalted"), (2, "divine")]),
     ["Món không có máu: giá thật nhiều khả năng THẤP hơn các món tương tự tìm được"], LAB,
     {"exalted": 1.0, "divine": 300.0}, "poe2"),
    ("Heavy Belt", 50, L([(20, "chaos"), (25, "chaos"), (30, "chaos"), (1, "divine")]), [], None,
     {"chaos": 1.0, "divine": 180.0}, "poe1"),
    ("Heavy Belt", 50, L([(20, "chaos"), (25, "chaos"), (30, "chaos"), (1, "divine")]), [], None, None, "poe1"),
    ("Vaal Regalia", 64, L([(2.5, "divine"), (12.5, "chaos"), (0.5, "divine")]), ["Ít món khớp đủ 5/5 → tự nới"],
     {"req": ["Base: Vaal Regalia", "iLvl ≥ 86"], "count": [], "need": 0, "of": 0}, {"chaos": 1.0, "divine": 180.0}, "poe1"),
    ("Ring", 30, L([(12, "chaos"), (13, "chaos")]), [], None, {"chaos": 1.0, "divine": 180.0}, "poe1"),
    ("Foul Staff", 0, [], [], {"req": ["pDPS ≥ 197"] + [f"Mod {i} ≥ {i}" for i in range(12)], "count": [], "need": 0, "of": 0},
     None, "poe1"),
]:
    price_cases.append({"title": title, "total": total, "listings": ls, "notes": notes, "labels": lab, "rates": rates,
                        "game": game, "lines": price_lines(title, {"total": total, "listings": ls}, notes, lab, rates, game)})
# giá poe.ninja (đồ bán theo lô PoE2): trả lời mẫu rút gọn; rune, verisium, xương Abyss là số thật lúc 14:46 26/12/2026,
# còn lại là số đặt ra để thử
from poe_tv import board, ninja
def _resp(kind, rows):
    return {"core": {"primary": "divine", "rates": {"exalted": 352.4, "chaos": 24.83}},
            "items": [{"id": f"{kind}-{i}", "name": r[0]} for i, r in enumerate(rows)],
            "lines": [{"id": f"{kind}-{i}", "primaryValue": r[1], "volumePrimaryValue": r[2]} for i, r in enumerate(rows)]}
NINJA = [
    _resp("runes", [("Warding Rune of Reinforcement", 0.01375, 2.12), ("Greater Ward Rune", 0.01399, 0.6526),
                    ("Greater Charging Rune", 0.008922, 0.1546), ("Warding Rune of Courage", 0.002838, 0.001892),
                    ("Rune of the Hunt", 0.5, 4), ("Ancient Rune of Control", 2.0, 40)]),
    _resp("verisium", [("Thaumaturgic Flux (Level 18)", 0.002674, 0.03878), ("Thaumaturgic Flux (Level 17)", 0.0021, 40),
                       ("Adaptive Alloy", 0.06713, 7.83), ("Rune of Liberation", 0.045, 60)]),
    _resp("abyss", [("Preserved Collarbone", 0.1603, 1266), ("Gnawed Jawbone", 0.01254, 4.38), ("Tecrod's Gaze", 23.07, 900)]),
    _resp("uncut", [("Uncut Skill Gem (Level 19)", 0.4, 500), ("Uncut Skill Gem (Level 20)", 2.4, 900)]),
    _resp("currency", [("Divine Orb", 1, 90000), ("Exalted Orb", 1 / 352.4, 9000), ("Mirror of Kalandra", 3291.6, 9000),
                       ("Orb of Annulment", 0.273, 5659), ("Scroll of Wisdom", 0.000001, 20), ("No Price", None, None)]),
]
D2 = data.load("poe2")
TB = ninja.Table(NINJA, [*D2.others, *D2.gems], at=0)
ninja_finds = []
for text, level in [("PRESERVEDCOLLARBONE", None), ("Preserved Colarbone", None), ("Thaumaturgic Flux (Level 18)", None),
                    ("ThaumaturgicFlux (Level18)", None), ("Thaumaturgic Flux (Leve1 l7)", None), ("THAUMATURGIC FLUX", 18),
                    ("Thaumaturgic Flux", None), ("Thaumaturgic Flux (Level 9)", None), ("Uncut Skill Gem", 20),
                    ("UNCUT SKILL GEM", 7), ("Mirror of Kalandra", None), ("Scroll of Wisdom", None), ("Exalted Orb", None),
                    # có trong dữ liệu nhưng poe.ninja mẫu không có giá: không được lấy giá món na ná
                    ("Gnawed Collarbone", None), ("Preserved Jawbone", None), ("Lesser Ward Rune", None), ("Greater Rune", None),
                    ("Herald of Ash", None), ("abc", None)]:
    e = TB.find(text, level)
    ninja_finds.append({"text": text, "level": level, "name": e.name if e else None, "resolve": TB.resolve(text),
                        "lines": TB.lines(e)[:-1] if e else None})          # dòng cuối là giờ tải theo múi giờ của máy

# giá unique lúc trade hết lượt: mẫu rút gọn, số thật trên poe.ninja lúc 13:57 27/12/2026 (Bramblejack: số đặt ra để thử)
def _uresp(rows):
    return {"core": {"primary": "divine", "rates": {"exalted": 341.4, "chaos": 24.0}},
            "lines": [{"name": n, "baseType": b, "primaryValue": v, "listingCount": c, "variant": ""} for n, b, v, c in rows]}
UNIQUES = [
    _uresp([("Runeseeker's Call", "Runic Fork", 315.0, 34), ("Runeseeker's Call", "Runemastered Runic Fork", 300.5, 22),
            ("Hiltless", "Arced Blade", 0.00265, 8144), ("Hiltless", "Runeforged Arced Blade", 0.3986, 225),
            ("Mjölner", "Torment Club", 0.1196, 2379), ("The Celestial Brace", "Runemastered Destroyer Mitts", 4.0, 1),
            ("Elysium", "Sickle Sword", 0.00265, 10000), ("Bramblejack", "Rusted Cuirass", 0.00001, 7324), ("No Price", "Ring", None, 3)]),
    _uresp([("Grand Spectrum", "Ruby", 38.0, 28), ("Grand Spectrum", "Sapphire", 13.0, 105), ("Grand Spectrum", "Emerald", 4.59, 83)]),
]
TU = ninja.UniqueTable(UNIQUES, at=0)
unique_finds = []
for name, base in [("Runeseeker's Call", "Runic Fork"), ("Runeseeker's Call", "Runemastered Runic Fork"), ("Hiltless", "Arced Blade"),
                   ("Hiltless", "Runeforged Arced Blade"), ("Hiltless", "Runemastered Arced Blade"), ("Hiltless", "Broadsword"),
                   ("Mjölner", "Torment Club"), ("The Celestial Brace", "Destroyer Mitts"),
                   ("The Celestial Brace", "Runemastered Destroyer Mitts"), ("Elysium", None), ("Bramblejack", "Rusted Cuirass"),
                   ("Grand Spectrum", "Sapphire"), ("Grand Spectrum", None), ("No Price", "Ring"), ("Heavy Belt", "Heavy Belt")]:
    e = TU.find(name, base)
    unique_finds.append({"name": name, "base": base, "found": e.base if e else None,
                         "lines": TU.lines(name, e)[:-1] if e else None})

# giới hạn tốc độ: máy chủ giả đếm lượt theo cửa sổ trượt, gồm cả lượt của máy khác trong nhà ([others]: giây gọi)
from poe_tv.trade import Limiter, locked_line
SEARCH_LIMIT = [(5, 10, 60), (15, 60, 300), (30, 300, 1800), (600, 21600, 3600)]
def _limit_case(name, gap, others, steps, limits=SEARCH_LIMIT):
    lim, hits, locked, t, out = Limiter(), [], 0.0, 1000.0, []
    others = [1000.0 + x for x in others]
    for _ in range(steps):
        while others and others[0] <= t:
            hits.append(others.pop(0))
        wait = lim.wait(t)
        step = {"t": t, "wait": round(wait, 6)}
        if wait <= 15:
            t = round(t + wait, 3)
            hits.append(t)
            for mx, window, penalty in limits:
                if locked <= t and sum(t - h < window for h in hits) > mx:
                    locked = t + penalty
            code = 429 if locked > t else 200
            head = {"X-Rate-Limit-Ip": ",".join("%d:%d:%d" % x for x in limits),
                    "X-Rate-Limit-Ip-State": ",".join(
                        f"{sum(t - h < w for h in hits)}:{w}:{int(max(0, locked - t))}" for _, w, _ in limits)}
            if code == 429:
                head["Retry-After"] = str(int(locked - t))
            lim.add(t)
            step.update(sent=t, code=code, headers=head, locked=lim.learn(head.get, code, t))
        out.append(step)
        t = round(t + gap, 3)
    return {"name": name, "steps": out}
limit_cases = [_limit_case("mot_minh", 4.0, [], 60), _limit_case("may_khac_cung_tra", 7.0, [20 + 32 * i for i in range(20)], 60),
               _limit_case("may_khac_tra_don", 6.0, [100 + i for i in range(12)], 40),
               _limit_case("fetch", 0.4, [], 60, [(12, 4, 10), (16, 12, 300), (50, 300, 300), (1000, 21600, 1800)])]
assert sum(s.get("code") == 429 for c in limit_cases[:2] for s in c["steps"]) == 0      # tự dừng trước khi bị khóa
assert any(s.get("code") == 429 for s in limit_cases[2]["steps"])                      # máy khác làm khóa: chờ đúng hạn
os.environ["TZ"] = "UTC"            # giờ hiện trong ô theo múi giờ của máy: bài kiểm thử dùng UTC
time.tzset()
lock_lines = [{"wait": w, "now": n, "line": locked_line(w, n)} for w, n in
              [(577, 1798205374.0), (0.2, 1798205400.0), (60, 1798205400.0), (3600, 1798243199.5), (16.4, 1798205399.9)]]


def _row(text, y, x1=550.0, h=26.0):
    return ocr.Line(text=text, x0=x1 - 13.0 * len(text), y0=float(y), x1=x1, y1=float(y) + h, conf=0.95)


# bảng "Runeshape Combinations": 3 ảnh TV thật (chỉ lưu dòng OCR; tham số 6, 7, 8) và các ca dựng sẵn.
# board_skill: ảnh 02/01/2027, mọi dòng đều là "Skill Level 20: …" (OCR ra cả "2o", "20o", "evel 2o:") → app không nhận bảng
_gem = dict((n, t) for n, _, t in SYNTH)["poe2_remnants_of_kalguur"]
BOARDS = [("board_5", sample_lines("board_5", _sys.argv[6] if len(_sys.argv) > 6 else None)),
          ("board_7", sample_lines("board_7", _sys.argv[7] if len(_sys.argv) > 7 else None)),
          ("board_skill", sample_lines("board_skill", _sys.argv[8] if len(_sys.argv) > 8 else None)),
          ("board_mixed", (1920, 1080, [_T("Runeshape Combinations", 237, cx=300, h=25), _row("Skill Level 2O: Leylines", 316),
                                        _row("Skil1 Leve| 19 Animus Exchange", 396), _row("2x Divine Orb", 476),
                                        _row("1x Thaumaturgic Flux (Level 18)", 556), _row("Skill Level 20: Not A Real Skill", 636)])),
          ("skills_no_label", (1920, 1080, [_row("Skill Level 20: Skyfall", 340), _row("SkillLevel20:Refutation", 420),
                                            _row("Skill Level 20: Hollow Shell", 500)])),
          ("gem_tooltip_skills", (1920, 1080, [_T("Runeshape Combinations", 237), _T("Skill Level 20: Rain of Blades", 280),
                                               _T("Skill Level 20: Explosive Transmutation", 316)])),
          ("board_no_label", (1920, 1080, [_row("1x Greater Ward Rune", 340), _row("3x Orb of Annulment", 420),
                                           _row("1x Divine Orb", 500), _row("Greater Charging Rune", 580)])),
          ("board_one_row", (1920, 1080, [_T("Runeshape Combinations", 237, cx=300, h=25), _row("10x Exalted Orb", 316)])),
          ("two_rows_no_label", (1920, 1080, [_row("1x Greater Ward Rune", 340), _row("1x Divine Orb", 420)])),
          ("npc_sold_list", (1920, 1080, [_row(f"{n}X {t}", 340 + 80 * i) for i, (n, t) in
                                          enumerate([(1, "CHAOS ORB"), (15, "DIVINE ORB"), (1, "EXALTED ORB"), (2, "DIVINE ORB")])])),
          ("gem_tooltip", _gem)]
board_cases = []
# giá skill ở 3 thời điểm: mới tra được vài skill, trang trade hết lượt, tra xong (chữ cái của tên → giá ex, ít người bán, chữ)
LOOKS = [{"rainofblades": [1.0, False, ""], "explosivetransmutation": [18.69, False, ""], "*": [None, False, board.WAIT]},
         {"rainofblades": [1.0, False, ""], "leylines": [3.5, True, ""], "*": [None, False, "khóa 20:39"]},
         {"explosivetransmutation": [18.69, False, ""], "voltaicbarrier": [3.0, False, ""], "animusexchange": [400.0, True, ""],
          "skyfall": [None, False, "0 tin"], "*": [1.0, False, ""]}]
for name, (W, H, lines) in BOARDS:
    rows = board.find(lines, W, TB)
    steps = []
    for lk in LOOKS:
        board.fill(rows, lambda key, level: lk.get(key, lk["*"]), TB)
        t = board.texts(rows, TB)
        steps.append({"look": lk, "priced": board.priced(rows), "texts": t, "boxes": board.place(rows, t, W, H) if rows else []})
    txt = board.texts(rows, TB)
    board_cases.append({"name": name, "width": W, "height": H,
                        "lines": [{"text": l.text, "x0": l.x0, "y0": l.y0, "x1": l.x1, "y1": l.y1} for l in lines],
                        "maybe": board.maybe(lines),
                        "rows": [{"name": r.name, "count": r.count, "price": r.entry.name if r.entry else None,
                                  "level": r.level, "key": r.key} for r in rows],
                        "steps": steps, "texts": txt, "boxes": board.place(rows, txt, W, H) if rows else [],
                        "area": list(board.area(rows, lines, W, H)) if rows else None})
assert [len(c["rows"]) for c in board_cases] == [5, 6, 6, 4, 3, 0, 4, 1, 0, 0, 0], [(c["name"], len(c["rows"])) for c in board_cases]

# đếm lỗ rune: hình dựng bằng số nguyên (hai bản vẽ y hệt): nền tối lốm đốm, khung viền sáng quanh món, mỗi lỗ là vòng sáng
# quanh lòng tối; kèm hình gây nhầm (lỗ của đồ đang mặc không có khung, lỗ đã gắn rune, khung không có lỗ)
def paint(c):
    y, x = np.mgrid[0:c["H"], 0:c["W"]]
    g = (x * 7 + y * 13 + (x * y) % 31) % 40 + 10
    for fx, fy, fw, fh in c["frames"]:
        for x0 in (fx - 1, fx + fw - 1):
            g[fy:fy + fh, x0:x0 + 3] = 230
    for cx, cy, r_in, r_out, fill in c["rings"]:
        d = (x - cx) ** 2 + (y - cy) ** 2
        g[d < r_out * r_out] = 170
        g[d < r_in * r_in] = fill
    return g.astype(np.uint8)


def _sock(name, w, h, n, H=1080, cell=52.6, frame=True, fill=15, worn=False):
    W, x0, y0, fw, fh = H * 16 // 9, H, H * 6 // 10, round(w * cell), round(h * cell)
    if y0 + fh > H:
        y0 = H - fh - 2
    at = [(x0 + round(fw / 2 + dx * cell), y0 + round(fh / 2 + dy * cell)) for dx, dy in sockets.LAYOUT.get((w == 1, n), ())]
    if worn:                                   # nửa trên màn hình: đồ đang mặc có lỗ trống, không có khung sáng
        at += [(x0 + 60, y0 - 260), (x0 + 60 + round(cell), y0 - 260)]
    c = {"name": name, "W": W, "H": H, "w": w, "h": h, "box": [x0 - 80, y0 - 250, x0 + 300, y0 - 4],
         "frames": [[x0, y0, fw, fh]] if frame else [],
         "rings": [[x, y, round(0.31 * cell), round(0.40 * cell), fill] for x, y in at]}
    return {**c, "expect": sockets.count(paint(c), c["box"], w, h)}
socket_cases = [_sock("no 3", 2, 4, 3), _sock("gay 2", 2, 4, 2), _sock("mu 1", 2, 2, 1, worn=True), _sock("ao 3", 2, 3, 3),
                _sock("ao 4", 2, 3, 4), _sock("giao 2", 1, 4, 2), _sock("dua 1", 1, 3, 1), _sock("giao 3", 1, 4, 3),
                _sock("no 3, 720p", 2, 4, 3, H=720, cell=35.1), _sock("no 3, cua so lech 4%", 2, 4, 3, cell=50.5),
                _sock("khong khung", 2, 4, 3, frame=False), _sock("da gan rune", 2, 4, 2, fill=150),
                _sock("khong lo", 2, 4, 0, worn=True)]
print([(c["name"], c["expect"]) for c in socket_cases])
assert [c["expect"] for c in socket_cases] == [3, 2, 1, 3, 4, 2, 1, 3, 3, 3, None, None, None]
json.dump({"cases": cases, "parse_cases": parse_cases, "mods": checks, "names": names, "price_cases": price_cases,
           "ninja": {"responses": NINJA, "finds": ninja_finds, "uniques": UNIQUES, "unique_finds": unique_finds,
                     "rates": TB.rates()},
           "skill_query": query.skill("Rain of Blades", 20), "socket_cases": socket_cases,
           "limit_cases": limit_cases, "lock_lines": lock_lines, "board_cases": board_cases}, open(sys.argv[1], "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print("ok", [ (c["name"], c.get("expect", {}).get("title")) for c in cases])
for f in ninja_finds + unique_finds + lock_lines: print(f)
for c in board_cases: print(c["name"], [r["name"] for r in c["rows"]], [s["texts"] for s in c["steps"]])
