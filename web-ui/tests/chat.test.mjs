import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

/**
 * Erstellt ein schlankes, sicheres Mini-DOM fuer Tests ohne echten Browser.
 * Wenn irgendwo versehentlich innerHTML gesetzt wuerde, wird das explizit aufgezeichnet.
 */
function createFakeDom() {
    let innerHtmlWriteCount = 0;

    function createElement(tagName) {
        const element = {
            tagName: tagName.toUpperCase(),
            className: "",
            type: "",
            value: "",
            disabled: false,
            style: {},
            children: [],
            attributes: {},
            listeners: {},
            classList: {
                _set: new Set(),
                add(cls) { this._set.add(cls); },
                remove(cls) { this._set.delete(cls); },
                contains(cls) { return this._set.has(cls); },
                toggle(cls) {
                    if (this._set.has(cls)) {
                        this._set.delete(cls);
                        return false;
                    }
                    this._set.add(cls);
                    return true;
                }
            },
            _textContent: "",
            get textContent() {
                return this._textContent;
            },
            set textContent(val) {
                this._textContent = String(val);
            },
            get innerHTML() {
                return "";
            },
            set innerHTML(val) {
                innerHtmlWriteCount += 1;
            },
            appendChild(child) {
                this.children.push(child);
                return child;
            },
            setAttribute(key, val) {
                this.attributes[key] = String(val);
            },
            addEventListener(type, fn) {
                this.listeners[type] = fn;
            },
            querySelector() {
                return null;
            },
            focus() {
                // Fokus im Test ohne Wirkung
            }
        };
        return element;
    }

    const elementsById = {};
    const document = {
        documentElement: createElement("html"),
        body: createElement("body"),
        createElement: createElement,
        getElementById(id) {
            if (!elementsById[id]) {
                elementsById[id] = createElement("div");
            }
            return elementsById[id];
        }
    };

    return {
        document: document,
        elementsById: elementsById,
        getInnerHtmlWriteCount: function () {
            return innerHtmlWriteCount;
        }
    };
}

/**
 * Laedt web-ui/app.js in eine isolierte VM-Sandbox mit Fake-DOM, Fake-EventSource und Fake-fetch.
 */
function loadAppSandbox(options) {
    const fakeDom = createFakeDom();
    const createdStreams = [];
    const fetchCalls = [];

    class FakeEventSource {
        constructor(url) {
            this.url = url;
            this.closed = false;
            createdStreams.push(this);
        }
        close() {
            this.closed = true;
        }
    }

    const storageMap = new Map();
    const fakeStorage = {
        getItem(key) { return storageMap.has(key) ? storageMap.get(key) : null; },
        setItem(key, val) { storageMap.set(key, String(val)); },
        removeItem(key) { storageMap.delete(key); }
    };

    const fakeFetch = async function (url, init) {
        fetchCalls.push({ url: url, init: init });
        if (options && typeof options.fetchHandler === "function") {
            return options.fetchHandler(url, init);
        }
        return { ok: true, status: 202, json: async () => ({}) };
    };

    const moduleObj = { exports: {} };
    const sandbox = {
        document: fakeDom.document,
        localStorage: fakeStorage,
        sessionStorage: fakeStorage,
        EventSource: FakeEventSource,
        fetch: fakeFetch,
        console: console,
        setTimeout: setTimeout,
        clearTimeout: clearTimeout,
        module: moduleObj,
        exports: moduleObj.exports
    };

    const appPath = path.join(__dirname, "..", "app.js");
    const appCode = fs.readFileSync(appPath, "utf8");
    vm.runInNewContext(appCode, sandbox, { filename: "app.js" });

    return {
        api: moduleObj.exports,
        fakeDom: fakeDom,
        createdStreams: createdStreams,
        fetchCalls: fetchCalls
    };
}

/**
 * Sucht rekursiv alle Nachfahren-Elemente mit einer bestimmten CSS-Klasse.
 */
function findByClass(node, className) {
    if (node.className && node.className.split(" ").includes(className)) {
        return node;
    }
    for (let i = 0; i < node.children.length; i++) {
        const found = findByClass(node.children[i], className);
        if (found) {
            return found;
        }
    }
    return null;
}

test("S6: Fremder Text mit HTML/XSS (<img src=x onerror=alert(1)>) wird strikt als Text gesetzt", function () {
    const env = loadAppSandbox();
    env.api.setCurrentUserForTest("Alice");

    const xssPayload = "<img src=x onerror=alert(1)>";
    const message = {
        id: "aaaaaaaa-0000-0000-0000-000000000001",
        roomId: "11111111-1111-1111-1111-111111111111",
        sender: "Bob",
        text: xssPayload,
        sentAt: "2026-12-18T12:00:00Z"
    };

    const rowEl = env.api.createMessageElement(message);
    const bubbleEl = findByClass(rowEl, "message-bubble");

    assert.ok(bubbleEl, "Nachrichtenblase muss erzeugt werden.");
    assert.equal(bubbleEl.textContent, xssPayload, "Der Text muss woertlich ueber textContent gesetzt sein.");
    assert.equal(bubbleEl.children.length, 0, "Es duerfen keine HTML-Kindelemente (z. B. <img>) erzeugt werden.");
    assert.equal(env.fakeDom.getInnerHtmlWriteCount(), 0, "innerHTML darf niemals beschrieben werden.");
});

test("S5: Nach Neuverbindung erscheint dieselbe Nachricht nicht doppelt (seenIds)", function () {
    const env = loadAppSandbox();
    const room = {
        id: "11111111-1111-1111-1111-111111111111",
        messages: [],
        seenIds: new Set(),
        lastEventId: null
    };

    const msg1 = {
        id: "bbbbbbbb-0000-0000-0000-000000000001",
        roomId: room.id,
        sender: "Alice",
        text: "Vor Neustart",
        sentAt: "2026-12-18T12:00:00Z"
    };
    const msg2 = {
        id: "bbbbbbbb-0000-0000-0000-000000000002",
        roomId: room.id,
        sender: "Bob",
        text: "Nach Neustart",
        sentAt: "2026-12-18T12:00:05Z"
    };

    assert.equal(env.api.addMessageIfNew(room, msg1), true);
    // Erneute Zustellung nach Reconnect / Verlaufs-Reload mit derselben ID:
    assert.equal(env.api.addMessageIfNew(room, msg1), false, "Bekannte ID muss abgewiesen werden.");
    assert.equal(env.api.addMessageIfNew(room, msg2), true);
    assert.equal(env.api.addMessageIfNew(room, msg2), false, "Auch zweite ID darf nur einmal vorkommen.");

    assert.equal(room.messages.length, 2, "Es duerfen genau 2 eindeutige Nachrichten im Raum stehen.");
    assert.equal(room.lastEventId, msg2.id);
});

test("S4: Raumwechsel schliesst den alten SSE-Stream sauber", function () {
    const env = loadAppSandbox();
    env.api.openRoomStream("11111111-1111-1111-1111-111111111111");
    assert.equal(env.createdStreams.length, 1);
    assert.equal(env.createdStreams[0].closed, false);

    // Wechsel in einen zweiten Raum
    env.api.openRoomStream("22222222-2222-2222-2222-222222222222");
    assert.equal(env.createdStreams.length, 2);
    assert.equal(env.createdStreams[0].closed, true, "Alter EventSource muss geschlossen worden sein.");
    assert.equal(env.createdStreams[1].closed, false, "Neuer EventSource muss aktiv bleiben.");
});

test("S6 & S7: Leere Nachricht wird nicht gesendet; bei HTTP-502 bleibt der Text im Eingabefeld", async function () {
    const env = loadAppSandbox({
        fetchHandler: async function () {
            return { ok: false, status: 502, json: async () => ({}) };
        }
    });

    env.api.setCurrentUserForTest("Alice");
    env.api.setActiveRoomForTest("11111111-1111-1111-1111-111111111111");

    const inputEl = env.fakeDom.elementsById["message-input"];
    const errorBannerEl = env.fakeDom.elementsById["send-error-banner"];

    // 1. Leere Nachricht (nur Leerzeichen) darf keinen POST ausloesen (S6)
    inputEl.value = "     ";
    await env.api.sendMessage({ preventDefault: function () {} });
    assert.equal(env.fetchCalls.length, 0, "Leere Nachricht darf nicht an den Server gesendet werden.");

    // 2. Echte Nachricht bei gestopptem chat-service (HTTP 502) -> Text bleibt stehen (S7)
    inputEl.value = "Wichtige Nachricht waehrend Ausfall";
    await env.api.sendMessage({ preventDefault: function () {} });
    assert.equal(env.fetchCalls.length, 1);
    assert.equal(inputEl.value, "Wichtige Nachricht waehrend Ausfall",
            "Bei Sendefehler muss der Text im Eingabefeld bleiben.");
    assert.equal(errorBannerEl.classList.contains("hidden"), false,
            "Fehlermeldung muss sichtbar angezeigt werden.");
});
