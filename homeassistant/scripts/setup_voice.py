#!/usr/bin/env python3
"""Prepare Home Assistant for the counter display's hands-free voice. Safe to re-run.

    python3 homeassistant/scripts/setup_voice.py [--wake-word hey_jarvis]
    python3 homeassistant/scripts/setup_voice.py --wake-word "okay counter"    (your own model, see below)

1. Installs and starts the openWakeWord add-on (Home Assistant OS / Supervised only) and adds its
   Wyoming integration, which gives wake_word.openwakeword.
2. Puts the wake word ("Hey Jarvis" unless --wake-word names another) on the preferred Assist
   pipeline (the tablet uses the preferred pipeline unless Counter Home's "voicePipeline" setting
   names another).
3. Creates one script per dock tile (Radio, Spotify, YouTube TV, IPTV, Counter dashboard) so
   "turn on <app>" opens it on the tablet, exposes them and the hub's Spotify player to Assist, and
   gives the gate, garage doors, locks and sensors short aliases so "open the gate" just works.
4. Creates script.counter_show, the tool a conversation agent such as Claude uses to put a recipe,
   a list or steps on the tablet's conversation page instead of reading them all out.
5. Kitchen timers. Home Assistant only runs voice timers on satellites that register for them, which
   the tablet's websocket connection cannot do, so they run on the tablet (Counter Home 1.11+).
   An automation hands every sentence with "timer" in it to the tablet, which understands it and
   answers; script.counter_timer is the same for Claude ("remind me in ten minutes").

A wake word of your own ("okay counter") is an openWakeWord model you train once, about an hour in
Google's Colab with nothing to install: https://www.home-assistant.io/voice_control/create_wake_word/
Copy the .tflite file it gives you into /share/openwakeword on the Home Assistant machine (create
the folder), then run this script with --wake-word and the phrase or the file's name. It reloads
the openWakeWord integration so the new model shows up, and puts it on the pipeline.

Needs `pip install websockets`; token and URL as in ha_api.py.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ha_api  # noqa: E402
from push_dashboard import ws_call  # noqa: E402

ADDON = "core_openwakeword"
THRESHOLD, TRIGGER_LEVEL = 0.6, 2        # stricter than the add-on's 0.5 and 1, which fire on televisions

ALIASES = {
    "cover.gate_switch_gate": ["gate", "the gate", "driveway gate"],
    "switch.garage_opener_single": ["single garage door", "small garage door", "single garage"],
    "switch.garage_opener_double": ["double garage door", "big garage door", "double garage"],
    "lock.w_garage_entry_deadbolt": ["garage door lock", "west garage lock", "garage entry"],
    "lock.touchscreen_deadbolt_z_wave_plus": ["back door", "back porch door", "back porch lock"],
    "switch.fireplace_switch_fireplace_switch": ["fireplace"],
    "fan.hot_tub_jets_1": ["hot tub jets", "jets"],
    "switch.hot_tub_lights": ["hot tub lights"],
    "light.man_cave": ["man cave lights"],
    "switch.front_porch": ["front porch lights", "porch lights"],
    # Questions: "what is the outside temperature", "how warm is the hot tub", "what's the weather"
    "sensor.main_outdoor_temperature_2": ["outside temperature", "outdoor temperature", "temperature outside"],
    "sensor.hot_tub_current_temperature": ["hot tub temperature", "hot tub water temperature"],
    "sensor.main_thermostat_humidity_2": ["indoor humidity", "humidity inside"],
    "climate.main": ["thermostat", "house thermostat", "heat"],
    "weather.kgcc_daynight": ["weather", "gillette weather"],
}

# One script per dock tile, so "turn on <name>" opens the app on the tablet. The spoken aliases are
# set on the script entities below (SCRIPT_ALIASES); the path is the tile label in Counter Home.
SCRIPTS = {
    "counter_radio": {
        "alias": "Radio",
        "icon": "mdi:radio",
        "description": "Opens the Radio (Audacy) tile on the counter display. Say: turn on the radio.",
        "sequence": [{"action": "rest_command.counter_display", "data": {"path": "launch?app=Radio"}}],
        "mode": "single",
    },
    "counter_music": {
        "alias": "Spotify",
        "icon": "mdi:spotify",
        "description": "Opens the Music (Spotify) tile on the counter display. Say: turn on Spotify.",
        "sequence": [{"action": "rest_command.counter_display", "data": {"path": "launch?app=Music"}}],
        "mode": "single",
    },
    "counter_live_tv": {
        "alias": "YouTube TV",
        "icon": "mdi:youtube-tv",
        "description": "Opens the Live TV (YouTube TV) tile on the counter display. Say: turn on YouTube TV.",
        "sequence": [{"action": "rest_command.counter_display", "data": {"path": "launch?app=Live TV"}}],
        "mode": "single",
    },
    "counter_iptv": {
        "alias": "IPTV",
        "icon": "mdi:television-classic",
        "description": "Opens the IPTV tile on the counter display. Say: turn on IPTV.",
        "sequence": [{"action": "rest_command.counter_display", "data": {"path": "launch?app=IPTV"}}],
        "mode": "single",
    },
    "counter_call": {
        "alias": "Video call",
        "icon": "mdi:video",
        "description": "Opens Google Meet (the Call tile) on the counter display to start a video call. Say: start a video call.",
        "sequence": [{"action": "rest_command.counter_display", "data": {"path": "launch?app=Call"}}],
        "mode": "single",
    },
    "counter_dashboard": {
        "alias": "Counter dashboard",
        "icon": "mdi:tablet-dashboard",
        "description": "Brings the counter display back to its dashboard. Say: turn on the counter dashboard.",
        "sequence": [{"action": "rest_command.counter_display", "data": {"path": "home"}}],
        "mode": "single",
    },
}

# Tools for a conversation agent (Claude). The agent reads the description and the fields, and calls
# the script when it fits; nobody says these by name, so they get no spoken aliases.
AGENT_SCRIPTS = {
    "counter_show": {
        "alias": "Show on the counter display",
        "icon": "mdi:text-box-outline",
        "description": (
            "Shows text on the conversation page of the counter display in the kitchen, to be read "
            "rather than heard: a recipe, an ingredient list, numbered steps, a conversion table, a "
            "schedule, or any answer longer than two or three sentences. Write the text in Markdown "
            "(## headings, numbered steps, - bullet lists, **bold**). After calling this, say only "
            "one short sentence aloud, such as \"The recipe is on the screen.\""
        ),
        "fields": {
            "title": {
                "name": "Title",
                "description": "A short heading, such as the name of the recipe.",
                "example": "Buttermilk pancakes",
                "selector": {"text": {}},
            },
            "text": {
                "name": "Text",
                "description": "The full text, in Markdown. Up to about 8,000 characters.",
                "required": True,
                "selector": {"text": {"multiline": True}},
            },
        },
        "sequence": [{
            "action": "rest_command.counter_display",
            "data": {"path": "conversation/show?title={{ title | default('') | urlencode }}"
                             "&text={{ text | urlencode }}"},
        }],
        "mode": "queued",
    },
}

# What Counter Home answered, as a sentence to say. rest_command gives {content, status}; content is
# the tablet's JSON, with "say" in it.
SAY = (
    "{% set c = r.content if r is defined and r is mapping else none %}"
    "{{ c.say if c is mapping and c.say is defined else "
    "\"The counter display didn't answer, so the timer was not changed.\" }}"
)

AGENT_SCRIPTS["counter_timer"] = {
    "alias": "Kitchen timer on the counter display",
    "icon": "mdi:timer-outline",
    "description": (
        "Starts, changes, pauses, cancels or checks a kitchen timer on the counter display. In this "
        "house timers run on the counter display, so use this tool for every timer or countdown "
        "request (\"remind me in ten minutes\", \"twelve minutes for the pasta\", \"how long does the "
        "roast have\"), even though this device is said not to be able to start timers. The result is "
        "a sentence saying what happened; pass it on briefly."
    ),
    "fields": {
        "command": {
            "name": "Command",
            "description": "start a new timer; add time to one (negative seconds take time off); pause, "
                           "resume or cancel one; stop one that is ringing; status says what is left.",
            "required": True,
            "selector": {"select": {"options": ["start", "add", "pause", "resume", "cancel", "stop", "status"]}},
        },
        "seconds": {
            "name": "Seconds",
            "description": "For start: the length in seconds (600 for ten minutes). For add: the seconds to add.",
            "selector": {"number": {"min": -86400, "max": 86400, "mode": "box"}},
        },
        "name": {
            "name": "Name",
            "description": "What the timer is for, one or two words (pasta, eggs). For start it names the "
                           "new timer; otherwise it says which one, and \"all\" with cancel cancels every timer.",
            "selector": {"text": {}},
        },
    },
    "sequence": [
        {
            "action": "rest_command.counter_display",
            "data": {"path": "timer/{{ command }}?seconds={{ seconds | default(0) | int(0) }}"
                             "&name={{ name | default('') | urlencode }}"},
            "response_variable": "r",
            "continue_on_error": True,
        },
        {"variables": {"answer": {"result": SAY}}},
        {"stop": "Answered", "response_variable": "answer"},
    ],
    "mode": "queued",
}

# Sentence triggers are tried before Home Assistant's own sentences and before the conversation
# agent. These catch everything Home Assistant's built-in timer sentences match (they all contain
# the word "timer") and a few ways of asking without it; the tablet works out what was meant.
TIMER_SENTENCES = [
    "{before} (timer|timers)",
    "{before} (timer|timers) {after}",
    "(timer|timers) {after}",
    "how (much|long) [time] [is] (left|remaining)",
    "how much (longer|time) [is there]",
    "(stop|silence|cancel|turn off|shut off) [the|that] (alarm|beeping|ringing|buzzer|beeper)",
]

AUTOMATIONS = {
    "counter_timer_voice": {
        "alias": "Counter display, kitchen timers by voice",
        "description": (
            "Hands timer requests (\"set a timer for ten minutes\", \"cancel the pasta timer\") to the "
            "counter display, which runs the timers and answers. Without this, Home Assistant "
            "answers that timers are not supported on this device. It applies to every Assist "
            "device: turn it off if a voice satellite with timers of its own joins the house."
        ),
        "mode": "queued",
        "triggers": [{"trigger": "conversation", "command": TIMER_SENTENCES}],
        "actions": [
            {
                "action": "rest_command.counter_display",
                "data": {"path": "timer/voice?text={{ trigger.sentence | urlencode }}"},
                "response_variable": "r",
                "continue_on_error": True,
            },
            {"set_conversation_response": SAY},
        ],
    },
}

# Assist's built-in matcher only reliably matches scripts by alias, so the names are repeated here.
SCRIPT_ALIASES = {
    "script.counter_radio": ["radio", "the radio", "Audacy"],
    "script.counter_music": ["Spotify", "music", "the music app", "Spotify on the hub"],
    "script.counter_live_tv": ["YouTube TV", "live TV", "YouTube TV on the hub"],
    "script.counter_iptv": ["IPTV", "Telvizio", "the IPTV app"],
    "script.counter_call": ["video call", "a video call", "Google Meet", "Meet", "the call app"],
    "script.counter_dashboard": ["counter dashboard", "the dashboard", "the hub dashboard", "the counter display"],
}

# Spotify sees the tablet as a Connect device, so the built-in media sentences ("pause the hub",
# "next song on the hub", "set the hub volume to 40") work once the player is exposed.
MEDIA_PLAYERS = {
    "media_player.spotify_beauhill": ["the hub", "hub music", "kitchen music", "the counter speaker"],
}


def supervisor(endpoint: str, method: str = "get", data: dict | None = None, timeout: int = 60):
    msg = {"type": "supervisor/api", "endpoint": endpoint, "method": method, "timeout": timeout}
    if data is not None:
        msg["data"] = data
    (r,) = asyncio.run(ws_call([msg]))
    return r.get("data", r) if isinstance(r, dict) else r


def wake_word_entity() -> str | None:
    for e in ha_api.get("/api/states"):
        if e["entity_id"].startswith("wake_word."):
            return e["entity_id"]
    return None


def step_sensitivity(threshold: float | None, trigger_level: int | None) -> None:
    """How sure the add-on must be of a wake word, and for how many 80 ms steps in a row or nearly so.

    Its own defaults (0.5, once) fire on televisions. A value somebody chose by hand is kept unless
    the command line asks for another.
    """
    info = supervisor(f"/addons/{ADDON}/info")
    options = dict(info.get("options") or {})
    for name, asked, stock, ours in (("threshold", threshold, 0.5, THRESHOLD),
                                     ("trigger_level", trigger_level, 1, TRIGGER_LEVEL)):
        if name not in options:
            print(f"  this version of the add-on has no {name} option; left alone")
        elif asked is not None or options[name] == stock:
            options[name] = asked if asked is not None else ours
    if options == (info.get("options") or {}):
        print(f"  sensitivity unchanged: {options}")
        return
    supervisor(f"/addons/{ADDON}/options", "post", {"options": options})
    supervisor(f"/addons/{ADDON}/restart", "post", timeout=300)
    print(f"  sensitivity set: threshold {options.get('threshold')}, trigger level {options.get('trigger_level')}")
    time.sleep(5)


def step_addon(threshold: float | None = None, trigger_level: int | None = None) -> None:
    comps = ha_api.get("/api/config")["components"]
    if "hassio" not in comps:
        print("  no Supervisor: install openWakeWord (or any Wyoming wake word service) by hand")
        return
    info = supervisor(f"/addons/{ADDON}/info")
    if info.get("state") == "started":
        print("  openWakeWord add-on already running")
    else:
        if not info.get("version"):
            print("  installing openWakeWord add-on (a few minutes on a Pi)...")
            supervisor(f"/store/addons/{ADDON}/install", "post", timeout=900)
        print("  starting openWakeWord add-on")
        supervisor(f"/addons/{ADDON}/options", "post", {"boot": "auto", "watchdog": True})
        supervisor(f"/addons/{ADDON}/start", "post", timeout=300)
        time.sleep(5)
    step_sensitivity(threshold, trigger_level)

    entries = ha_api.get("/api/config/config_entries/entry?domain=wyoming")
    if any("openwakeword" in e["title"].lower() for e in entries):
        print("  Wyoming entry for openWakeWord exists")
    else:
        # The add-on announces itself to Home Assistant; finish the discovered flow if there is one,
        # otherwise add it by its internal hostname.
        (progress,) = asyncio.run(ws_call([{"type": "config_entries/flow/progress"}]))
        flows = [f for f in progress if f.get("handler") == "wyoming"]
        if flows:
            r = ha_api.post(f"/api/config/config_entries/flow/{flows[0]['flow_id']}", {})
        else:
            f = ha_api.post("/api/config/config_entries/flow", {"handler": "wyoming"})
            r = ha_api.post(f"/api/config/config_entries/flow/{f['flow_id']}", {"host": "core-openwakeword", "port": 10400})
        print(f"  Wyoming: {r.get('type')} {r.get('title', r.get('reason', ''))}")
        time.sleep(3)


def step_agent(agent: str) -> None:
    """Make [agent] (a conversation.* entity, e.g. Claude) the pipeline's brain, with built-in
    sentences tried first so device commands stay instant and free."""
    if not any(s["entity_id"] == agent for s in ha_api.get("/api/states")):
        sys.exit(f"  no such conversation agent: {agent}")
    (lst,) = asyncio.run(ws_call([{"type": "assist_pipeline/pipeline/list"}]))
    pipeline = next(p for p in lst["pipelines"] if p["id"] == lst["preferred_pipeline"])
    if pipeline.get("conversation_engine") == agent and pipeline.get("prefer_local_intents"):
        print(f"  pipeline '{pipeline['name']}' already uses {agent}")
        return
    fields = ["name", "language", "conversation_language", "stt_engine", "stt_language",
              "tts_engine", "tts_language", "tts_voice", "wake_word_entity", "wake_word_id"]
    msg = {"type": "assist_pipeline/pipeline/update", "pipeline_id": pipeline["id"],
           **{k: pipeline.get(k) for k in fields if k in pipeline},
           "conversation_engine": agent, "prefer_local_intents": True}
    asyncio.run(ws_call([msg]))
    print(f"  pipeline '{pipeline['name']}': conversation agent {agent}, local sentences first")


def offered_wake_words(ww: str) -> dict[str, str]:
    (info,) = asyncio.run(ws_call([{"type": "wake_word/info", "entity_id": ww}]))
    return {w["id"]: w["name"] for w in info["wake_words"]}


def match_wake_word(wanted: str, ids: dict[str, str]) -> str | None:
    """The offered id for [wanted]: the id itself, or the model that reads the same.

    "Okay Counter", okay_counter and okay_counter.tflite all find a model whose id is okay_counter
    or okay_counter_v0.1 (a trained file may carry a version).
    """
    if wanted in ids:
        return wanted

    def norm(text: str) -> str:
        return re.sub(r"[^a-z0-9]+", "_", text.lower().removesuffix(".tflite")).strip("_")

    w = norm(wanted)
    for wid, name in ids.items():
        if w in (norm(wid), norm(name)) or norm(wid).startswith(w + "_v"):
            return wid
    return None


def reload_openwakeword() -> None:
    """New files in /share/openwakeword only show up after the Wyoming entry is reloaded."""
    for e in ha_api.get("/api/config/config_entries/entry?domain=wyoming"):
        if "openwakeword" in e["title"].lower():
            ha_api.post(f"/api/config/config_entries/entry/{e['entry_id']}/reload")
            print("  reloaded the openWakeWord integration to pick up new models")
    time.sleep(5)


def step_pipeline(wanted: str) -> None:
    ww = wake_word_entity()
    if not ww:
        print("  no wake_word entity yet; re-run once the openWakeWord add-on is up")
        return
    ids = offered_wake_words(ww)
    wake_word_id = match_wake_word(wanted, ids)
    if wake_word_id is None:
        reload_openwakeword()
        ww = wake_word_entity() or ww
        ids = offered_wake_words(ww)
        wake_word_id = match_wake_word(wanted, ids)
    if wake_word_id is None:
        sys.exit(
            f"  {ww} offers {', '.join(ids)}; '{wanted}' is not one of them.\n"
            "  For a wake word of your own, train it (about an hour, in the browser):\n"
            "    https://www.home-assistant.io/voice_control/create_wake_word/\n"
            "  copy the .tflite file to /share/openwakeword on the Home Assistant machine and re-run."
        )
    (lst,) = asyncio.run(ws_call([{"type": "assist_pipeline/pipeline/list"}]))
    pipeline = next(p for p in lst["pipelines"] if p["id"] == lst["preferred_pipeline"])
    if pipeline.get("wake_word_entity") == ww and pipeline.get("wake_word_id") == wake_word_id:
        print(f"  pipeline '{pipeline['name']}' already uses {ww} / {wake_word_id}")
        return
    fields = ["name", "language", "conversation_engine", "conversation_language", "stt_engine", "stt_language",
              "tts_engine", "tts_language", "tts_voice", "prefer_local_intents"]
    msg = {"type": "assist_pipeline/pipeline/update", "pipeline_id": pipeline["id"],
           **{k: pipeline.get(k) for k in fields if k in pipeline},
           "wake_word_entity": ww, "wake_word_id": wake_word_id}
    asyncio.run(ws_call([msg]))
    print(f"  pipeline '{pipeline['name']}': wake word {wake_word_id} on {ww}")


def step_scripts_and_aliases() -> None:
    for sid, body in {**SCRIPTS, **AGENT_SCRIPTS}.items():
        ha_api.post(f"/api/config/script/config/{sid}", body)
        print(f"  script.{sid} ({body['alias']})")
    time.sleep(3)  # saving scripts reloads them; aliases set during the reload are lost
    everything = {**ALIASES, **SCRIPT_ALIASES, **MEDIA_PLAYERS}
    msgs = [{"type": "config/entity_registry/update", "entity_id": e, "aliases": a} for e, a in everything.items()]
    results = asyncio.run(ws_call(msgs))
    print(f"  aliases set on {len(results)} entities")
    for aid, body in AUTOMATIONS.items():
        ha_api.post(f"/api/config/automation/config/{aid}", body)
        print(f"  automation {aid} ({body['alias']})")
    exposed = list(everything) + [f"script.{sid}" for sid in AGENT_SCRIPTS]
    asyncio.run(ws_call([{"type": "homeassistant/expose_entity", "assistants": ["conversation"],
                          "entity_ids": exposed, "should_expose": True}]))
    print(f"  {len(exposed)} entities exposed to Assist")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--wake-word", default="hey_jarvis",
                    help="hey_jarvis (the default), okay_nabu, alexa, hey_mycroft or hey_rhasspy, or a model of your own "
                         "in /share/openwakeword, by phrase or file name (\"okay counter\")")
    ap.add_argument("--threshold", type=float,
                    help=f"how sure openWakeWord must be, 0 to 1; higher fires less ({THRESHOLD} unless you changed it)")
    ap.add_argument("--trigger-level", type=int,
                    help=f"how many times in a row it must be that sure ({TRIGGER_LEVEL} unless you changed it)")
    ap.add_argument("--conversation-agent", metavar="ENTITY",
                    help="conversation.* entity to answer with, e.g. conversation.claude_conversation (Anthropic integration)")
    args = ap.parse_args()
    print("Wake word service"); step_addon(args.threshold, args.trigger_level)
    print("Assist pipeline"); step_pipeline(args.wake_word)
    if args.conversation_agent:
        print("Conversation agent"); step_agent(args.conversation_agent)
    print("Scripts, timers and aliases"); step_scripts_and_aliases()


if __name__ == "__main__":
    main()
