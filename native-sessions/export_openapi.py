#!/usr/bin/env python3
"""Exporteer het reviewbare native REST-contract met dezelfde strikte mutatieschema's."""
import json
from pathlib import Path
from native_api import SCHEMAS


def export():
    api = {"openapi": "3.1.0", "info": {"title": "Robberts native sessies", "version": "1.0.0"},
        "security": [{"serviceCertificate": []}], "components": {"securitySchemes": {"serviceCertificate": {"type": "mutualTLS"}}, "schemas": SCHEMAS}, "paths": {}}
    def add(path, method, action=None, query=(), parameters=()):
        operation = {"responses": {"200": {"description": "Uitkomst of ontvangst; lees de echte sessiestatus"},
            "400": {"description": "Ongeldige argumenten"}, "403": {"description": "Verkeerde service-identiteit of geweigerde actie"},
            "404": {"description": "Onbekende route/sessie"}, "409": {"description": "Conflict, extern schrijverschap of onzekere uitkomst"},
            "503": {"description": "Provider of uitkomst niet bevestigd; niet automatisch opnieuw starten"}}}
        params = [{"name": name, "in": "path", "required": True, "schema": {"type": "string"}} for name in parameters]
        params += [{"name": name, "in": "query", "required": False, "schema": {"type": "string"}} for name in query]
        if params: operation["parameters"] = params
        if action: operation["requestBody"] = {"required": True, "content": {"application/json": {"schema": {"$ref": "#/components/schemas/" + action}}}}
        api["paths"].setdefault(path, {})[method] = operation
    prefix = "/native/v1"
    add(prefix + "/capabilities", "get"); add(prefix + "/projects", "get")
    add(prefix + "/projects/create", "post", "project_create")
    add(prefix + "/sessions", "get", query=("engine", "cursor", "limit", "search"))
    add(prefix + "/sessions/start", "post", "start")
    add(prefix + "/sessions/{engine}/{sessionId}", "get", query=("cursor",), parameters=("engine", "sessionId"))
    for action in ("message", "interrupt", "handoff"):
        add(prefix + "/sessions/{engine}/{sessionId}/" + action, "post", action, parameters=("engine", "sessionId"))
    add(prefix + "/approvals", "get", query=("engine",))
    add(prefix + "/approvals/{engine}/{approvalId}/reply", "post", "reply", parameters=("engine", "approvalId"))
    return api


if __name__ == "__main__":
    Path(__file__).with_name("openapi.json").write_text(json.dumps(export(), ensure_ascii=False, indent=2) + "\n")
