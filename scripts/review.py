#!/usr/bin/env python3
"""Review one local Simmis request on a private Linux terminal."""
import argparse
import json
import os
from pathlib import Path
import select
import socket
import stat
import struct
import sys
import termios
import time


def show(tty, review):
    # Quote all data, including control characters, newlines and bidi markers.
    def field(name, value):
        print(name, json.dumps(value, ensure_ascii=True), file=tty)

    if review["action"] == "mcp-read":
        print("Grant read-only MCP access to the requesting client and its provider.", file=tty)
        print("Includes all published text, file names and later updates during the grant.", file=tty)
        field("Client label (supplied by the requester)", review["label"])
        field("Room", review["room"])
        field("Memory", review["memory"])
        field("Exact path", review["path"])
        field("Duration in minutes", review["minutes"])
        return "Enter the reference from your own room-mcp.py grant terminal", review["reference"]
    if review["action"] == "telegram-mirror-v2":
        if review["audience"] != "members" or review["storage"] != "encrypted" or review["provider"] != "Telegram":
            raise ValueError()
        print("Make the main chat of this room and a Telegram group one conversation, also after logout and restart.", file=tty)
        print("EVERYTHING said in the main chat from now on, also by assistants, is sent to everybody in the group.", file=tty)
        print("No message is confirmed here. People of the room can ask its assistants from the group.", file=tty)
        print("What the group writes is kept for the readers below and whoever joins the room later.", file=tty)
        for name in ("bot", "bot-id", "group", "chat-id", "admin-id", "room", "room-id", "readers"):
            field(name, review[name])
        return "Type CONNECT to connect this group", "CONNECT"
    if review["action"] == "slack-read-v1":
        if (review["audience"] != "fixed" or review["storage"] != "memory-only"
                or review["provider"] != "Slack"):
            raise ValueError()
        print("Share up to 15 public Slack posts from the past day. Refresh about once a minute.", file=tty)
        print("Only proceed if allowed to share with every reader below. No sending or thread replies.", file=tty)
        for name in ("workspace", "channel", "group", "bot-id", "room", "room-id", "readers"):
            field(name, review[name])
        field("Expires", time.strftime("%Y-%m-%d %H:%M:%S UTC", time.gmtime(review["expires"] / 1000)))
        return "Type READ to attach this channel", "READ"
    if review["action"] in ("mail-send-v1", "mail-send-shared-v1"):
        shared = review["action"] == "mail-send-shared-v1"
        if shared:
            print("The room suggested this wording. Later mail may be missing. Check the conversation first.", file=tty)
            for name in ("room", "room-id", "suggested-by", "suggested-at"):
                field(name, review[name])
        else:
            field("Copied at", review["observed"])
        print("Send one real plain text reply. The host rechecks the original first.", file=tty)
        print("The recipient also receives the original Message-ID as the reply reference.", file=tty)
        for name in ("via", "destination", "from", "to", "subject", "target", "text"):
            field(name, review[name])
        return "Type SEND to submit this exact reply once", "SEND"
    if review["action"] == "mail-resolve-v1":
        field("From", review["from"])
        field("Uncertain attempt", review["claim"])
        print("Check the provider first. This permits new replies and never resends the old one.", file=tty)
        return "Type CHECKED to acknowledge", "CHECKED"

    def valid_window(item):
        limit = item["limit"]
        return type(limit) is int and 50 <= limit <= 200 and item["source"].get("window", 50) == limit

    if review["action"] == "share-mirror-v1":
        for name in ("room", "room-id", "readers", "account", "label", "head"):
            field(name, review[name])
        for row in review["files"]:
            field("File", row)
        print("Readers can copy previews. Only this version is shared, until withdrawal or host restart.", file=tty)
        return "Type SHARE to allow this room to read these files", "SHARE"
    if review["action"] in {"file-proposal-v1", "file-merge-v1", "file-manual-v1"}:
        for name in ("provider", "address", "mirror", "head", "location", "file", "path", "version", "before", "after"):
            field(name, review[name])
        if "source" in review:
            field("Accepted Memory file", review["source"])
        if "filename" in review:
            field("Replacement file", review["filename"])
        if review["action"] == "file-manual-v1":
            print("Merge locally and end room sharing. You must upload the file yourself. Refresh to verify.", file=tty)
            return "Type LOCAL to merge for manual upload", "LOCAL"
        if review["action"] == "file-merge-v1":
            print("Merge locally, end room sharing, replace this file at the provider and refresh the mirror.", file=tty)
            return "Type MERGE to merge and sync once", "MERGE"
        print("Download this reviewed proposal only. Nothing changes at the provider.", file=tty)
        return "Type EXPORT to release the proposal for download", "EXPORT"
    if review["action"] == "mirror-sync-v1":
        for name in ("provider", "address", "label", "selection", "minutes", "days"):
            field(name, review[name])
        print("Refresh this private mirror on schedule and on supported provider notifications, including after sign-out and restart. New versions end prior room access.", file=tty)
        return "Type SCHEDULE to enable automatic refresh", "SCHEDULE"
    if review["action"] == "file-mirror-v1":
        for name in ("provider", "address", "label", "selection"):
            field(name, review[name])
        print("Refresh this private selection once, including new and changed files.", file=tty)
        print("Encrypted versions stay on this host after disconnect. Only the current files can be previewed.", file=tty)
        return "Type MIRROR to keep these private versions", "MIRROR"
    if review["action"] == "mirror-draft-v1":
        for name in ("provider", "address", "label", "mirror", "selection", "origin", "file",
                     "version", "size", "destination", "memory", "path", "basis"):
            field(name, review[name])
        print("This independent draft survives disconnect and can be shared later.", file=tty)
        return "Type COPY to create the draft", "COPY"
    if review["action"] == "file-import-v1":
        for name in ("provider", "address", "label", "selection", "destination", "memory", "basis"):
            field(name, review[name])
        for name in ("batch", "total", "skipped"):
            field(name, review[name])
        for row in review["files"]:
            field("File", row)
        print("Copy only these files into a new draft. Existing paths can be replaced on acceptance.", file=tty)
        print("The copy can remain in history after disconnect and may be shared with future readers.", file=tty)
        return "Type COPY to keep this independent copy", "COPY"
    if review["action"] == "calendar-copy-v1":
        print("Create a separate event on this account's primary calendar. Undo in Simmis will leave it there.", file=tty)
        for name in ("room", "provider", "address", "title", "from", "until", "guests"):
            field(name, review[name])
        if review["guests"]:
            return "Type INVITE to create the copy and invite every listed guest", "INVITE"
        return "Type COPY to create the event without guests", "COPY"
    if review["action"] == "personal-calendar-v1":
        for name in ("provider", "address", "calendar", "label", "room-id"):
            field(name, review[name])
        print("Show event times and titles only to you in My assistants and Timelines.", file=tty)
        print("Private and confidential events show as Busy. Refresh every five minutes after sign-out too.", file=tty)
        print("Stop in room settings or restart the host.", file=tty)
        return "Type SHOW to start your personal calendar", "SHOW"
    if review["action"] == "personal-gaps-v1":
        for name in ("provider", "address", "calendar", "label", "room-id"):
            field(name, review[name])
        print("Let models in My assistants see gaps across calendars you allow, without event details.", file=tty)
        print("Answers can remain in history. Stop in room settings or restart the host.", file=tty)
        return "Type ALLOW to include this calendar in availability checks", "ALLOW"
    if review["action"] == "group-gaps-v1":
        for name in ("provider", "address", "calendar", "label", "room", "room-id"):
            field(name, review[name])
        print("Allow current and future room members to ask assistants for common gaps including you.", file=tty)
        print("No event details. Gaps may reveal your schedule, stay in room history and reach linked chats.", file=tty)
        print("Stop in My assistants, leave the room or restart the host to end access.", file=tty)
        return "Type SHARE to include this calendar in group availability checks", "SHARE"
    if review["action"] == "team-calendar-v1":
        for name in ("provider", "address", "calendar", "label", "room", "room-id", "readers"):
            field(name, review[name])
        print("Show busy times in Timelines for everyone listed and all future readers.", file=tty)
        print("Room assistants can find gaps in shared calendars. Answers may remain in room history.", file=tty)
        if review.get("titles?"):
            print("Include event titles except for private and confidential events.", file=tty)
        if review.get("room-calls?"):
            print("Show room call links for eligible events at location Simmis.", file=tty)
        print("Refresh every five minutes after sign-out too. Stop in room settings or restart the host.", file=tty)
        return "Type SHARE to show this calendar in the room", "SHARE"
    if review["action"] == "external-account-v1":
        field("Provider", review["label"])
        field("Account", review["address"])
        field("Permission", review["description"])
        print("Keep this permission encrypted on this host, including after sign-out and restart.", file=tty)
        print("Verify the account now. Sync, sharing and sending require separate approval.", file=tty)
        return "Type CONNECT to continue to the provider", "CONNECT"
    if review["action"] == "mail-sync-v1":
        if (review["storage"] != "private-plaintext-file" or not valid_window(review)
                or review["minutes"] != 15 or review["days"] != 7):
            raise ValueError()
        field("Private mail selection", review["source"])
        print("Use the host credential or local mirror every 15 minutes for seven days, even after logout.", file=tty)
        if review["source"]["provider"] == "gmail" and "window" in review["source"]:
            print("Read mailbox history to check for changes.", file=tty)
        print(f"Replace up to {review['limit']} messages and small attachments. Plaintext stays after disconnect.", file=tty)
        return "Type SYNC to start. No room sharing or sending.", "SYNC"
    if review["action"] == "gmail-refresh-v1":
        if (review["storage"] != "private-plaintext-file" or not valid_window(review)
                or review["source"]["provider"] != "gmail"):
            raise ValueError()
        field("Gmail selection", review["source"])
        if review["source"].get("account"):
            print("Includes sent and archived mail. Excludes drafts, spam and trash.", file=tty)
        if "window" in review["source"]:
            print("Read mailbox history to check for changes.", file=tty)
        print(f"Read up to {review['limit']} messages and replace the private plaintext file on this host.", file=tty)
        print("Text and small attachments remain after disconnect until removed. No sharing or sending.", file=tty)
        return "Type REFRESH to update this copy once", "REFRESH"
    prepare = review["action"] == "gmail-prepare-v1"
    share = review["action"] == "gmail-share-v1"
    verify = prepare or review["action"] == "gmail-check-once-v1"
    if (share or prepare) and (review["scope"] not in ("message", "thread")
                               or review["audience"] != "fixed" or not review.get("pair")):
        raise ValueError()
    if verify:
        if (review["audience"] != "fixed" or review["shares"] is not False
                or review["storage"] != "memory-only"
                or review["retains"] != ["selected-text", "history-cursor"]
                or review["reads"] != ["account-identity", "selected-raw-messages", "mailbox-wide-change-metadata"]):
            raise ValueError()
        print("Check selected mail with Google. Nothing will be shared or sent.", file=tty)
    elif share:
        print("Share this verified Gmail text with everyone listed below, including quoted mail.", file=tty)
    elif review["action"] == "mail-rehearsal":
        print("Private mail rehearsal. No access will be granted. Nothing will be sent.", file=tty)
    else:
        raise ValueError()
    field("Source", review["source"])
    field("Selection", review["scope"])
    if not share:
        field("Copied at (Unix milliseconds)", review["observed"])
        field("Partial copy", review["partial"])
    for index, message in enumerate(review["messages"], 1):
        field(f"Message {index}", message)
    print("End of preview. Attachments, edits and future messages are excluded from the preview.", file=tty)
    field("Room", review["room"])
    field("Room ID", review["room-id"])
    for reader in review["readers"]:
        field("Current reader", reader)
    if review["audience"] == "members":
        print("Future room members would also see this history.", file=tty)
    elif review["audience"] == "fixed":
        print("Only these readers. A membership change would require another review.", file=tty)
    else:
        raise ValueError()
    if share:
        print("Readers can copy this text. Room comments can outlive the selection.", file=tty)
        print("Readers can suggest replies. Only you can confirm sending separately. No agent access.", file=tty)
        print("Repeat Google checks about every 30 seconds until access ends.", file=tty)
        field("Access limits (durations and Unix times in milliseconds)", review["limits"])
        return "Type SHARE to let these readers see the text in Conversations", "SHARE"
    if verify:
        print("Read account identity, selected raw messages including attachments, and", file=tty)
        print("mailbox-wide change metadata, including changes to unrelated mail.", file=tty)
        if prepare:
            print("Keep verified text and history cursor in memory for a separate sharing decision.", file=tty)
            print("Stay here for the second prompt. Only SHARE grants room access and repeated checks.", file=tty)
        else:
            print("Retain selected text and history cursor in memory only during this check.", file=tty)
        field("Access limits (durations and Unix times in milliseconds)", review["limits"])
        return "Type VERIFY to check this selection with Google", "VERIFY"
    return "Type REHEARSE to finish this private check", "REHEARSE"


def receive(server, tty, keyboard, pair=None):
    peer, _ = server.accept()
    with peer:
        peer.settimeout(120)
        _, uid, _ = struct.unpack("3i", peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        if uid != os.geteuid():
            raise PermissionError()
        with peer.makefile("rb") as incoming:
            prompt = json.loads(incoming.read(8 * 1024 * 1024 + 1))
        review = prompt["review"]
        if pair is None:
            if review["action"] == "gmail-share-v1":
                raise ValueError()
        elif review["action"] != "gmail-share-v1" or pair != (prompt["person"], review["pair"]):
            raise ValueError()
        print("Simmis person", json.dumps(prompt["person"]), file=tty)
        question, expected = show(tty, prompt["review"])
        expires = prompt["expires"]
        if pair is not None or review["action"] in {"share-mirror-v1", "file-proposal-v1", "file-merge-v1", "file-manual-v1"}:
            expires = min(expires, review["valid-until"])
        remaining = expires / 1000 - time.time()
        if remaining <= 0 or not expected:
            raise ValueError()
        # Ignore anything entered before the full request was shown.
        tty.flush()
        termios.tcflush(keyboard, termios.TCIFLUSH)
        print(f"{question} or press Enter to decline ({int(remaining)} seconds left).",
              file=tty, flush=True)
        if not select.select([keyboard], [], [], remaining)[0]:
            print("Expired.", file=tty)
            return
        answer = keyboard.readline().rstrip("\n")
        if answer == expected and time.time() * 1000 < expires:
            peer.sendall(prompt["id"].encode("ascii"))
            if review["action"] == "gmail-prepare-v1":
                print("Checking Google. If the check fails, close this reviewer.", file=tty, flush=True)
                return (prompt["person"], review["pair"])
            print("Answer returned. Check Simmis for the result.", file=tty)
        else:
            print("Declined or expired.", file=tty)


def review_once(path, tty, keyboard):
    directory = path.parent.lstat()
    if not (path.is_absolute() and stat.S_ISDIR(directory.st_mode)
            and directory.st_uid == os.geteuid() and stat.S_IMODE(directory.st_mode) == 0o700):
        sys.exit("Use an absolute socket path in your own private directory (mode 0700).")
    os.umask(0o077)
    with socket.socket(socket.AF_UNIX) as server:
        server.bind(str(path))
        try:
            server.listen(1)
            server.settimeout(120)
            print("Ready for one Simmis request. Start it now.", file=tty, flush=True)
            pair = receive(server, tty, keyboard)
            if pair is not None:
                server.settimeout(65)
                receive(server, tty, keyboard, pair)
        finally:
            path.unlink(missing_ok=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("socket", type=Path)
    args = parser.parse_args()
    try:
        with open("/dev/tty", "r", encoding="utf-8") as keyboard, open("/dev/tty", "w", encoding="utf-8") as terminal:
            review_once(args.socket, terminal, keyboard)
    except (OSError, ValueError, KeyError, TypeError, KeyboardInterrupt):
        sys.exit("Review unavailable or cancelled. Check the terminal and socket path.")
