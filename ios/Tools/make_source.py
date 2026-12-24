#!/usr/bin/env python3
"""Genera apps.json (fuente de SideStore/AltStore, formato v2) para PulseApp.

Uso: make_source.py <Info.plist de la app compilada> <ipa> <build> <url base> <fuente> <nota>
La versión sale del propio Info.plist (SideStore exige que coincida con la del .ipa).
"""
import json
import os
import plistlib
import sys
from datetime import datetime, timezone


def main():
    plist_path, ipa_path, build, base_url, source_url, note = sys.argv[1:7]
    with open(plist_path, "rb") as f:
        info = plistlib.load(f)
    version = info["CFBundleShortVersionString"]
    build_version = info["CFBundleVersion"]
    if build_version != build:
        sys.exit(f"CFBundleVersion {build_version} no coincide con el build {build}")
    privacy = {k: v for k, v in info.items() if k.startswith("NS") and k.endswith("UsageDescription")}
    ipa_name = os.path.basename(ipa_path)
    source = {
        "name": "PulseApp",
        "identifier": "com.pulseapp.source",
        "sourceURL": source_url,
        "subtitle": "PulseApp para iPhone",
        "description": "Versiones de PulseApp para instalar y actualizar desde SideStore.",
        "iconURL": f"{base_url}/icon.png",
        "tintColor": "#00F88A",
        "apps": [
            {
                "name": "PulseApp",
                "bundleIdentifier": info["CFBundleIdentifier"],
                "developerName": "PulseApp",
                "subtitle": "Tu WHOOP sin suscripción",
                "localizedDescription": "Lee tu WHOOP por Bluetooth y calcula recuperación, sueño, esfuerzo y estrés en el móvil.",
                "iconURL": f"{base_url}/icon.png",
                "tintColor": "#00F88A",
                "category": "health",
                "versions": [
                    {
                        "version": version,
                        "buildVersion": build_version,
                        "date": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                        "localizedDescription": note,
                        "downloadURL": f"{base_url}/{ipa_name}",
                        "size": os.path.getsize(ipa_path),
                        "minOSVersion": info.get("MinimumOSVersion", "16.0"),
                    }
                ],
                "appPermissions": {"entitlements": [], "privacy": privacy},
            }
        ],
        "news": [],
    }
    json.dump(source, sys.stdout, ensure_ascii=False, indent=2)
    sys.stdout.write("\n")


if __name__ == "__main__":
    main()
