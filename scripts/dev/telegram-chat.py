#!/usr/bin/env python3
"""Finds the chat with our Telegram bot and writes its ID into infra/.env (make telegram-chat).

The token is part of the address one has to call. In a browser it would stay in the history,
so this asks instead, and never prints it. Anybody can write to a bot: with more than one
chat it only lists them, and CHAT=<id> says which one is yours. Codes will go there.
"""
import json
import os
import pathlib
import re
import sys
import urllib.error
import urllib.request

FILE = pathlib.Path(os.environ.get("ENV_FILE") or pathlib.Path(__file__).resolve().parents[2] / "infra/.env")
API = os.environ.get("TELEGRAM_API", "https://api.telegram.org")


def ask(token, what):
    try:
        with urllib.request.urlopen(f"{API}/bot{token}/{what}", timeout=15) as answer:
            return json.load(answer)["result"]
    except urllib.error.HTTPError as e:
        sys.exit({401: "Telegram does not know this token: copy it again from @BotFather.", 404: "This is not a bot token: copy it again from @BotFather.",
                  409: "This bot has a webhook, or another program reads its messages. Make a new one for this project."}.get(e.code, f"Telegram answers HTTP {e.code}."))
    except OSError as e:   # its text could repeat the address
        sys.exit(f"Telegram cannot be reached ({type(e).__name__}).")


text = FILE.read_text()
token = re.search(r"^TELEGRAM_BOT_TOKEN=(.*)$", text, re.M)
token = token[1].strip() if token else ""
if not re.fullmatch(r"[0-9]+:[A-Za-z0-9_-]+", token):
    sys.exit("TELEGRAM_BOT_TOKEN in infra/.env is " + ("not a bot token (<number>:<letters>)." if token else "empty: ask @BotFather for a bot (/newbot)."))

bot = ask(token, "getMe")["username"]
chats = {}
for update in ask(token, "getUpdates"):
    chat = (update.get("message") or update.get("my_chat_member") or {}).get("chat")
    if chat:
        chats[str(chat["id"])] = chat.get("title") or " ".join(filter(None, (chat.get("first_name"), chat.get("last_name")))) or "?"
if not chats:
    sys.exit(f'Nobody has written to the bot yet. Open https://t.me/{bot}, press Start, send "hi", and try again.')
mine = os.environ.get("CHAT") or (next(iter(chats)) if len(chats) == 1 else "")
if mine not in chats:
    sys.exit("Which one is yours? make telegram-chat CHAT=<number>\n" + "\n".join(f"  {i}  {name}" for i, name in chats.items()))

line = f"TELEGRAM_CHAT_ID={mine}"
text, found = re.subn(r"^TELEGRAM_CHAT_ID=.*$", line, text, flags=re.M)
FILE.write_text(text if found else text.rstrip("\n") + "\n" + line + "\n")   # the file keeps its rights
print(f"Codes will go to the chat with {chats[mine]} (bot @{bot}). Now: make prod-up STAND_INS=yes")
