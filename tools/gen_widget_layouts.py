#!/usr/bin/env python3
"""Generate launcher previews and the list / paired-row layouts for each widget style."""
from pathlib import Path
import xml.etree.ElementTree as ET

OUT = Path(__file__).resolve().parents[1] / 'android/app/src/main/res/layout'
STYLES = {
    # primary, secondary, accent, sunrise, rule
    "plain": ("Primary", "Secondary", "Accent", "Sun", "Rule"),
    "material": ("Primary", "MaterialSecondary", "Accent", "Sun", "Rule"),
    "gradient": ("OnBrand", "OnBrandFaint", "OnBrand", "OnBrand", "BrandRule"),
}


def view(parent, tag, width="match_parent", height="wrap_content", name=None, **attrs):
    if name:
        attrs["id"] = "@+id/widget_" + name
    params = {"layout_width": width, "layout_height": height, **attrs}
    return ET.SubElement(parent, tag, {"android:" + k: v for k, v in params.items() if v is not None})


def color(key):
    return "@color/widget" + key


def label(parent, size, ink, name=None, sample=None, **attrs):
    return view(parent, "TextView", name=name, textSize=f"{size}sp", textColor=color(ink),
                maxLines="1", includeFontPadding="false", ellipsize="end",
                text="@string/widget_" + sample if sample else None, **attrs)


def gap(parent, name=None, hidden=False):
    view(parent, "FrameLayout", height="0dp", layout_weight="1", name=name,
         visibility="gone" if hidden else None)


def icon(parent, asset, ink, name=None, size="18dp", **attrs):
    view(parent, "ImageView", size, size, name=name, src="@drawable/ic_" + asset,
         tint=color(ink), importantForAccessibility="no", **attrs)


def today_header(parent, style, **layout):
    ink, _, accent, _, _ = STYLES[style]
    header = view(parent, "LinearLayout", orientation="horizontal", gravity="center_vertical", **layout)
    label(header, 15, ink, "today_title", sample="today", fontFamily="sans-serif-medium", width="wrap_content")
    icon(header, "check", accent, "today_check", layout_marginStart="5dp")


def punch_row(parent, style, i, preview=False, **layout):
    ink, muted, accent, sun, _ = STYLES[style]
    slot, asset, tint = ("am", "sun", sun) if i == 1 else ("pm", "sunset", accent)
    row = view(parent, "LinearLayout", orientation="horizontal", gravity="center_vertical", **layout)
    icon(row, asset, tint, slot + "_icon", size="20dp", layout_marginEnd="4dp")
    label(row, 14, muted, slot + "_time", sample=slot, width="wrap_content",
          layout_marginEnd="8dp", fontFeatureSettings="tnum")
    label(row, 15, ink, slot, f"preview_city_{i}" if preview else None,
          width="0dp", layout_weight="1", fontFamily="sans-serif-medium")


def rank_header(parent, style, preview=False, wide=False, **layout):
    _, muted, accent, sun, _ = STYLES[style]
    header = view(parent, "LinearLayout", name="header", gravity="center_vertical", orientation="horizontal", **layout)
    label(header, 13, "OnBrandYear" if style == "gradient" else muted, "year", "preview_year" if preview else None,
          width="0dp", layout_weight="1", fontFamily="sans-serif-medium")
    if not wide:
        icon(header, "check", accent, "check", size="15dp", layout_marginEnd="2dp")
        label(header, 11, accent, "status", "preview_status" if preview else None, width="wrap_content")
        if not preview:
            label(header, 11, sun, "pending", "pending", width="wrap_content", visibility="gone")


def rank_row(parent, style, i, preview=False, wide=False, **layout):
    ink, muted, accent, _, _ = STYLES[style]
    row = view(parent, "LinearLayout", name=f"row_{i}", orientation="horizontal",
               baselineAligned="true", visibility=None if preview else "gone", **layout)
    label(row, 16, ink, f"city_{i}", f"preview_city_{i}" if preview else None,
          width="0dp", layout_weight="1", fontFamily="sans-serif-medium")
    label(row, 18 if wide else 20, accent, f"days_{i}", f"preview_days_{i}" if preview else None,
          width="wrap_content", fontFamily="sans-serif-medium", fontFeatureSettings="tnum", layout_marginStart="4dp")
    label(row, 12, muted, f"unit_{i}", "unit_day", width="wrap_content", layout_marginStart="2dp")


def paired_rows(style):
    """One or two cities share their vertical positions with the morning and evening punches."""
    _, muted, _, _, rule = STYLES[style]
    root = ET.Element("FrameLayout", {
        "xmlns:android": "http://schemas.android.com/apk/res/android",
        "android:id": "@+id/widget_root",
        "android:layout_width": "match_parent",
        "android:layout_height": "match_parent",
        "android:background": "@drawable/widget_bg_" + style,
        "android:padding": "14dp",
    })
    body = view(root, "LinearLayout", height="match_parent", orientation="vertical")
    # Leave the same 10dp on either side of the 1dp divider as in the full list.
    left = dict(width="0dp", layout_weight="1", layout_marginEnd="10dp")
    right = dict(width="0dp", layout_weight="1", layout_marginStart="11dp")

    def pair(**attrs):
        return view(body, "LinearLayout", orientation="horizontal", gravity="center_vertical",
                    baselineAligned="false", **attrs)

    header = pair()
    today_header(header, style, **left)
    rank_header(header, style, **right)
    gap(body, "punch_group_top")
    for i in (1, 2):
        if i == 2:
            view(body, "FrameLayout", paddingTop="16dp", name="punch_gap")
        row = pair()
        punch_row(row, style, i, name=f"punch_{i}", **left)
        rank_row(row, style, i, wide=True, **right)
    gap(body, "punch_group_bottom")
    # The hint uses only the left half, with the same 21dp gutter as the rows.
    footer = pair(weightSum="2")
    label(footer, 13, muted, "hint", visibility="gone", width="0dp", layout_weight="1", layout_marginEnd="21dp")
    view(root, "FrameLayout", "1dp", "match_parent", background=color(rule), layout_gravity="center_horizontal")
    return xml_text(root)


def build(style, preview=False, wide=False):
    _, muted, _, _, rule = STYLES[style]
    root = ET.Element("LinearLayout", {
        "xmlns:android": "http://schemas.android.com/apk/res/android",
        "android:id": "@+id/widget_root",
        "android:layout_width": "match_parent",
        "android:layout_height": "match_parent",
        "android:orientation": "horizontal",
        "android:baselineAligned": "false",
        "android:background": "@drawable/widget_bg_" + style,
        "android:padding": "14dp",
    })
    pane = dict(width="0dp", height="match_parent", layout_weight="1", orientation="vertical")
    if wide or not preview:
        left = view(root, "LinearLayout", name="today", **pane, visibility=None if wide else "gone")
        today_header(left, style)
        # Keep the two punches grouped, with flexible space above and below the pair.
        gap(left, "punch_group_top")
        for i in (1, 2):
            if i == 2:
                view(left, "FrameLayout", paddingTop="16dp", name="punch_gap")
            punch_row(left, style, i, preview)
        gap(left, "punch_group_bottom")
        if not preview:
            label(left, 13, muted, "hint", visibility="gone")
        view(root, "FrameLayout", "1dp", "match_parent", name="rule", background=color(rule),
             layout_marginHorizontal="10dp", visibility=None if wide else "gone")
    rank = view(root, "LinearLayout", name="rank", **pane)
    rank_header(rank, style, preview, wide)
    if not preview:
        view(rank, "TextView", name="empty", textSize="13sp", textColor=color(muted),
             layout_marginTop="8dp", visibility="gone", maxLines="3", ellipsize="end")
    for i in range(1, 4):
        gap(rank, f"gap_{i}", hidden=not preview)
        rank_row(rank, style, i, preview, wide)
    return xml_text(root)


def xml_text(root):
    ET.indent(root, "    ")
    xml = ET.tostring(root, encoding="unicode")
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<!-- Generated by tools/gen_widget_layouts.py -->\n' + xml + '\n')


if __name__ == "__main__":
    for style in STYLES:
        (OUT / f"widget_style_{style}.xml").write_text(build(style), encoding="utf-8")
        (OUT / f"widget_paired_{style}.xml").write_text(paired_rows(style), encoding="utf-8")
    for wide in (False, True):
        suffix = "_wide" if wide else ""
        (OUT / f"widget_preview{suffix}.xml").write_text(build("plain", True, wide), encoding="utf-8")
