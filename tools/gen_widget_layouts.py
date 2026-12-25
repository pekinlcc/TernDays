#!/usr/bin/env python3
"""Generate the launcher previews and the three resizable RemoteViews layouts."""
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


def build(style, preview=False, wide=False):
    ink, muted, accent, sun, rule = STYLES[style]
    medium = "sans-serif-medium"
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
        header = view(left, "LinearLayout", orientation="horizontal", gravity="center_vertical")
        label(header, 15, ink, "today_title", sample="today", fontFamily=medium, width="wrap_content")
        icon(header, "check", accent, "today_check", layout_marginStart="5dp")
        # Keep the two punches grouped, with flexible space above and below the pair.
        gap(left, "punch_group_top")
        for slot, asset, tint, sample in (("am", "sun", sun, "1"), ("pm", "sunset", accent, "2")):
            if slot == "pm":
                view(left, "FrameLayout", paddingTop="16dp", name="punch_gap")
            row = view(left, "LinearLayout", orientation="horizontal", gravity="center_vertical")
            icon(row, asset, tint, slot + "_icon", size="20dp", layout_marginEnd="4dp")
            label(row, 14, muted, slot + "_time", sample=slot, width="wrap_content",
                  layout_marginEnd="8dp", fontFeatureSettings="tnum")
            label(row, 15, ink, slot, "preview_city_" + sample if preview else None,
                  width="0dp", layout_weight="1", fontFamily=medium)
        gap(left, "punch_group_bottom")
        if not preview:
            label(left, 13, muted, "hint", visibility="gone")
        view(root, "FrameLayout", "1dp", "match_parent", name="rule", background=color(rule),
             layout_marginHorizontal="10dp", visibility=None if wide else "gone")
    rank = view(root, "LinearLayout", name="rank", **pane)
    header = view(rank, "LinearLayout", name="header", gravity="center_vertical", orientation="horizontal")
    label(header, 13, "OnBrandYear" if style == "gradient" else muted, "year", "preview_year" if preview else None,
          width="0dp", layout_weight="1", fontFamily=medium)
    if not wide:
        icon(header, "check", accent, "check", size="15dp", layout_marginEnd="2dp")
        label(header, 11, accent, "status", "preview_status" if preview else None, width="wrap_content")
        if not preview:
            label(header, 11, sun, "pending", "pending", width="wrap_content", visibility="gone")
    if not preview:
        view(rank, "TextView", name="empty", textSize="13sp", textColor=color(muted),
             layout_marginTop="8dp", visibility="gone", maxLines="3", ellipsize="end")
    for i in range(1, 4):
        gap(rank, f"gap_{i}", hidden=not preview)
        row = view(rank, "LinearLayout", name=f"row_{i}", orientation="horizontal",
                   baselineAligned="true", visibility=None if preview else "gone")
        label(row, 16, ink, f"city_{i}", f"preview_city_{i}" if preview else None,
              width="0dp", layout_weight="1", fontFamily=medium)
        label(row, 18 if wide else 20, accent, f"days_{i}", f"preview_days_{i}" if preview else None,
              width="wrap_content", fontFamily=medium, fontFeatureSettings="tnum", layout_marginStart="4dp")
        label(row, 12, muted, f"unit_{i}", "unit_day", width="wrap_content", layout_marginStart="2dp")
    ET.indent(root, "    ")
    xml = ET.tostring(root, encoding="unicode")
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<!-- Generated by tools/gen_widget_layouts.py -->\n' + xml + '\n')


if __name__ == "__main__":
    for style in STYLES:
        (OUT / f"widget_style_{style}.xml").write_text(build(style), encoding="utf-8")
    for wide in (False, True):
        suffix = "_wide" if wide else ""
        (OUT / f"widget_preview{suffix}.xml").write_text(build("plain", True, wide), encoding="utf-8")
