"use strict";

/*
 * Chat-Oberflaeche (Abgabe 3 / Bewertung 3).
 * Spricht ausschliesslich ueber relative Pfade (/api/messages und /stream) mit dem Gateway (nginx),
 * damit Same-Origin gilt und kein CORS erforderlich ist (S1).
 * Saemtlicher Benutzer- und Nachrichtentext wird ausschliesslich ueber .textContent eingesetzt (XSS-Schutz, S6).
 */

const STORAGE_KEY_ACCOUNTS = "m321_chat_accounts";
const SESSION_KEY_ACTIVE_USER = "m321_chat_active_user";
const STORAGE_KEY_ROOMS = "m321_chat_rooms";
const STORAGE_KEY_THEME = "m321_chat_theme";
const STORAGE_KEY_DESIGN = "m321_chat_design";
const STORAGE_KEY_AVATAR = "m321_chat_avatar";

const AVATAR_CLASSES = [
    "avatar-blue",
    "avatar-emerald",
    "avatar-amber",
    "avatar-violet",
    "avatar-slate"
];

/** Leichtgewichtige Profil-Symbole (null Bild-Overhead). */
const PROFILE_SYMBOLS = [
    "🚀", "🦊", "🎧", "⚡", "🐱", "💻", "🎮", "🌟",
    "🔥", "🛡️", "🐼", "🎨", "🧠", "🌊", "🏔️", "🤖"
];

/** Fertige Farbschablonen-Vorlagen fuer das Design-Menue. */
const THEME_PRESETS = [
    {
        id: "ocean",
        name: "Ozean Blau",
        accent: "#2563eb",
        ownBubble: "#2563eb",
        otherBubble: "#f1f5f9",
        chatBg: "#f8fafc",
        darkOtherBubble: "#1e293b",
        darkChatBg: "#020617"
    },
    {
        id: "emerald",
        name: "Smaragd",
        accent: "#059669",
        ownBubble: "#059669",
        otherBubble: "#ecfdf5",
        chatBg: "#f7fee7",
        darkOtherBubble: "#064e3b",
        darkChatBg: "#022c22"
    },
    {
        id: "violet",
        name: "Violett",
        accent: "#7c3aed",
        ownBubble: "#7c3aed",
        otherBubble: "#f5f3ff",
        chatBg: "#faf5ff",
        darkOtherBubble: "#2e1065",
        darkChatBg: "#0f0720"
    },
    {
        id: "sunset",
        name: "Sonnenuntergang",
        accent: "#ea580c",
        ownBubble: "#ea580c",
        otherBubble: "#fff7ed",
        chatBg: "#fffbeb",
        darkOtherBubble: "#431407",
        darkChatBg: "#1c0a04"
    },
    {
        id: "rose",
        name: "Nordic Rose",
        accent: "#e11d48",
        ownBubble: "#e11d48",
        otherBubble: "#fff1f2",
        chatBg: "#fdf2f8",
        darkOtherBubble: "#4c0519",
        darkChatBg: "#1a040b"
    },
    {
        id: "graphite",
        name: "Graphit Minimal",
        accent: "#334155",
        ownBubble: "#334155",
        otherBubble: "#e2e8f0",
        chatBg: "#f8fafc",
        darkOtherBubble: "#1e293b",
        darkChatBg: "#090d16"
    }
];

/** Standard-Raeume mit festen UUIDs (Allgemein entspricht dem Demo-Raum aus db/01-schema.sql). */
const DEFAULT_ROOMS = [
    {
        id: "11111111-1111-1111-1111-111111111111",
        name: "Allgemein",
        avatarClass: "avatar-blue"
    },
    {
        id: "22222222-2222-2222-2222-222222222222",
        name: "Projekt M321",
        avatarClass: "avatar-emerald"
    },
    {
        id: "33333333-3333-3333-3333-333333333333",
        name: "Off-Topic",
        avatarClass: "avatar-amber"
    }
];

// Anwendungszustand
let currentUser = null;
let loginMode = "login";
let rooms = [];
let activeRoomId = null;
let activeEventSource = null;
let streamWasDisconnected = false;
let searchQuery = "";
let toastTimer = null;

// Design- und Profilbild-Zustand (lokal im Browser gespeichert, nie in PostgreSQL)
let designSettings = {
    presetId: "ocean",
    customColors: false,
    accent: "#2563eb",
    ownBubble: "#2563eb",
    otherBubble: "#f1f5f9",
    chatBg: "#f8fafc",
    fontSize: "normal",
    density: "normal"
};

let profileAvatar = {
    type: "initials",
    value: ""
};

// DOM-Referenzen
const roomListEl = document.getElementById("room-list");
const currentUsernameEl = document.getElementById("current-username");
const accountRoleEl = document.getElementById("account-role");
const logoutBtn = document.getElementById("logout-btn");
const profileAvatarBtn = document.getElementById("profile-avatar-btn");
const profileAvatarDisplayEl = document.getElementById("profile-avatar-display");
const searchInputEl = document.getElementById("search-input");

// Login-Overlay Elemente
const loginOverlayEl = document.getElementById("login-overlay");
const loginTitleEl = document.getElementById("login-title");
const tabLoginBtn = document.getElementById("tab-login-btn");
const tabRegisterBtn = document.getElementById("tab-register-btn");
const loginFormEl = document.getElementById("login-form");
const loginUsernameEl = document.getElementById("login-username");
const loginPasswordEl = document.getElementById("login-password");
const loginErrorEl = document.getElementById("login-error");
const loginSubmitBtn = document.getElementById("login-submit-btn");
const savedAccountsSectionEl = document.getElementById("saved-accounts-section");
const savedAccountsListEl = document.getElementById("saved-accounts-list");
const activeAvatarEl = document.getElementById("active-avatar");
const activeRoomNameEl = document.getElementById("active-room-name");
const connectionDotEl = document.getElementById("connection-dot");
const connectionStatusEl = document.getElementById("connection-status");
const messagesContainerEl = document.getElementById("messages-container");
const messagesListEl = document.getElementById("messages-list");
const sendErrorBannerEl = document.getElementById("send-error-banner");
const sendErrorTextEl = document.getElementById("send-error-text");
const messageFormEl = document.getElementById("message-form");
const messageInputEl = document.getElementById("message-input");
const sendBtnEl = document.getElementById("send-btn");

const backToListBtn = document.getElementById("back-to-list-btn");
const designBtn = document.getElementById("design-btn");
const themeToggleBtn = document.getElementById("theme-toggle-btn");
const newRoomBtn = document.getElementById("new-room-btn");
const reconnectBtn = document.getElementById("reconnect-btn");
const copyRoomIdBtn = document.getElementById("copy-room-id-btn");
const infoBtn = document.getElementById("info-btn");

// Design-Modal Elemente
const designModalEl = document.getElementById("design-modal");
const closeDesignBtn = document.getElementById("close-design-btn");
const doneDesignBtn = document.getElementById("done-design-btn");
const resetDesignBtn = document.getElementById("reset-design-btn");
const themePresetsEl = document.getElementById("theme-presets");
const colorAccentEl = document.getElementById("color-accent");
const colorOwnBubbleEl = document.getElementById("color-own-bubble");
const colorOtherBubbleEl = document.getElementById("color-other-bubble");
const colorChatBgEl = document.getElementById("color-chat-bg");
const selectFontSizeEl = document.getElementById("select-font-size");
const selectDensityEl = document.getElementById("select-density");

// Avatar-Modal Elemente
const avatarModalEl = document.getElementById("avatar-modal");
const closeAvatarBtn = document.getElementById("close-avatar-btn");
const doneAvatarBtn = document.getElementById("done-avatar-btn");
const avatarModalPreviewEl = document.getElementById("avatar-modal-preview");
const symbolGridEl = document.getElementById("symbol-grid");
const avatarFileInputEl = document.getElementById("avatar-file-input");
const avatarInitialsBtn = document.getElementById("avatar-initials-btn");

// Neuer-Raum-Modal Elemente
const newRoomModalEl = document.getElementById("new-room-modal");
const closeModalBtn = document.getElementById("close-modal-btn");
const cancelModalBtn = document.getElementById("cancel-modal-btn");
const newRoomFormEl = document.getElementById("new-room-form");
const newRoomNameInputEl = document.getElementById("new-room-name");
const newRoomIdInputEl = document.getElementById("new-room-id");

const toastEl = document.getElementById("toast");
const toastMsgEl = document.getElementById("toast-message");

/**
 * Erzeugt die 2-stelligen Initialen fuer einen Raum- oder Benutzernamen.
 *
 * @param {string} name Anzeigename
 * @returns {string} Grossgeschriebene Initialen
 */
function buildInitials(name) {
    const trimmed = name.trim();
    if (trimmed.length === 0) {
        return "?";
    }
    const parts = trimmed.split(/\s+/);
    if (parts.length >= 2) {
        return (parts[0][0] + parts[1][0]).toUpperCase();
    }
    return trimmed.slice(0, 2).toUpperCase();
}

/**
 * Waehlt deterministisch eine Avatar-Farbklasse anhand eines Namens (fuer fremde Absender).
 *
 * @param {string} name Absendername
 * @returns {string} CSS-Klasse fuer die Avatar-Farbe
 */
function pickAvatarClassForName(name) {
    let hash = 0;
    for (let i = 0; i < name.length; i++) {
        hash = (hash * 31 + name.charCodeAt(i)) % 1000;
    }
    return AVATAR_CLASSES[Math.abs(hash) % AVATAR_CLASSES.length];
}

/**
 * Formatiert einen ISO-8601-Zeitstempel als lokale Uhrzeit (HH:MM).
 *
 * @param {string} isoString Zeitstempel aus dem Backend
 * @returns {string} Formatierte Uhrzeit
 */
function formatTime(isoString) {
    if (!isoString) {
        return "";
    }
    const date = new Date(isoString);
    if (Number.isNaN(date.getTime())) {
        return "";
    }
    return date.toLocaleTimeString("de-DE", { hour: "2-digit", minute: "2-digit" });
}

/**
 * Erzeugt eine neue UUID v4 fuer selbst angelegte Raeume.
 *
 * @returns {string} Gueltige UUID
 */
function generateUuid() {
    if (window.crypto && typeof window.crypto.randomUUID === "function") {
        return window.crypto.randomUUID();
    }
    return "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, function (char) {
        const random = Math.floor(Math.random() * 16);
        const value = char === "x" ? random : (random & 0x3) | 0x8;
        return value.toString(16);
    });
}

/**
 * Prueft, ob ein Text eine gueltige UUID im Standardformat ist.
 *
 * @param {string} value Eingabetext
 * @returns {boolean} true bei gueltiger UUID
 */
function isValidUuid(value) {
    const pattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
    return pattern.test(value);
}

/**
 * Zeigt eine kurze, unaufdringliche Toast-Meldung unten rechts an.
 *
 * @param {string} text Meldungstext
 */
function showToast(text) {
    toastMsgEl.textContent = text;
    toastEl.classList.add("visible");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () {
        toastEl.classList.remove("visible");
    }, 2600);
}

/**
 * Zeigt das Fehlerbanner ueber dem Eingabefeld an (z. B. wenn POST fehlschlaegt, S7).
 *
 * @param {string} text Fehlermeldung fuer die Nutzerin / den Nutzer
 */
function showSendError(text) {
    sendErrorTextEl.textContent = text;
    sendErrorBannerEl.classList.remove("hidden");
}

/**
 * Blendet das Fehlerbanner wieder aus, sobald das Senden erneut funktioniert.
 */
function hideSendError() {
    sendErrorTextEl.textContent = "";
    sendErrorBannerEl.classList.add("hidden");
}

/**
 * Aktualisiert den sichtbaren Verbindungsstatus (Punkt + Text) in der Chat-Kopfzeile.
 *
 * @param {string} state "connected", "connecting" oder "error"
 * @param {string} label Anzeigetext neben dem Raumnamen
 */
function setConnectionState(state, label) {
    connectionDotEl.className = "status-dot status-" + state;
    connectionStatusEl.textContent = label;
}

/**
 * Laedt alle lokal gespeicherten Accounts aus localStorage.
 *
 * @returns {object} Map von Benutzername (kleingeschrieben) -> Account-Objekt
 */
function loadAccounts() {
    try {
        const raw = localStorage.getItem(STORAGE_KEY_ACCOUNTS);
        if (raw) {
            const parsed = JSON.parse(raw);
            if (parsed && typeof parsed === "object") {
                return parsed;
            }
        }
    } catch (error) {
        return {};
    }
    return {};
}

/**
 * Speichert die lokale Account-Map in localStorage.
 *
 * @param {object} accounts Map aller lokalen Accounts
 */
function saveAccounts(accounts) {
    localStorage.setItem(STORAGE_KEY_ACCOUNTS, JSON.stringify(accounts));
}

/**
 * Erzeugt einen einfachen deterministischen Pruefwert fuer das lokale Passwort
 * (Platzhalter bis Keycloak/OIDC im spaeteren Schritt folgt).
 *
 * @param {string} password eingegebenes Passwort
 * @returns {string} einfacher Pruef-String
 */
function hashLocalPassword(password) {
    let hash = 5381;
    for (let i = 0; i < password.length; i++) {
        hash = ((hash << 5) + hash) + password.charCodeAt(i);
        hash = hash & 0xffffffff;
    }
    return String(hash);
}

/**
 * Gibt den Benutzernamen des aktuell angemeldeten Accounts zurueck.
 *
 * @returns {string} aktueller Benutzername
 */
function getCurrentSender() {
    if (currentUser && currentUser.trim().length > 0) {
        return currentUser;
    }
    return "Anonym";
}

/**
 * Wechselt im Login-Overlay zwischen "Anmelden" und "Account erstellen".
 *
 * @param {string} mode "login" oder "register"
 */
function setLoginMode(mode) {
    loginMode = mode;
    loginErrorEl.classList.add("hidden");
    loginErrorEl.textContent = "";

    if (mode === "register") {
        tabLoginBtn.classList.remove("active");
        tabRegisterBtn.classList.add("active");
        loginTitleEl.textContent = "Account erstellen";
        loginSubmitBtn.textContent = "Account erstellen & starten";
    } else {
        tabRegisterBtn.classList.remove("active");
        tabLoginBtn.classList.add("active");
        loginTitleEl.textContent = "Anmelden";
        loginSubmitBtn.textContent = "Anmelden";
    }
}

/**
 * Zeigt bereits lokal angelegte Accounts als Schnellauswahl im Login-Fenster an.
 */
function renderSavedAccounts() {
    const accounts = loadAccounts();
    const keys = Object.keys(accounts);
    savedAccountsListEl.textContent = "";

    if (keys.length === 0) {
        savedAccountsSectionEl.classList.add("hidden");
        return;
    }

    savedAccountsSectionEl.classList.remove("hidden");
    for (let i = 0; i < keys.length; i++) {
        const account = accounts[keys[i]];
        const chip = document.createElement("button");
        chip.type = "button";
        chip.className = "saved-account-chip";
        chip.textContent = account.username;
        chip.addEventListener("click", function () {
            setLoginMode("login");
            loginUsernameEl.value = account.username;
            loginPasswordEl.value = "";
            loginPasswordEl.focus();
        });
        savedAccountsListEl.appendChild(chip);
    }
}

/**
 * Zeigt das Login-Overlay an und schliesst waehrenddessen den laufenden SSE-Stream.
 */
function openLoginOverlay() {
    closeActiveStream();
    currentUser = null;
    currentUsernameEl.textContent = "Nicht angemeldet";
    accountRoleEl.textContent = "Bitte anmelden";
    loginPasswordEl.value = "";
    loginErrorEl.classList.add("hidden");

    const accounts = loadAccounts();
    if (Object.keys(accounts).length === 0) {
        setLoginMode("register");
    } else {
        setLoginMode("login");
    }

    renderSavedAccounts();
    loginOverlayEl.classList.remove("hidden");
    setTimeout(function () {
        loginUsernameEl.focus();
    }, 30);
}

/**
 * Schliesst das Login-Overlay ab, aktiviert den angemeldeten Account (inkl. eigenem Avatar)
 * und startet den Chat-Stream fuer den aktiven Raum.
 *
 * @param {string} username der angemeldete Benutzername
 */
function completeLogin(username) {
    currentUser = username;
    sessionStorage.setItem(SESSION_KEY_ACTIVE_USER, username);
    currentUsernameEl.textContent = username;
    accountRoleEl.textContent = "Angemeldet";
    loginOverlayEl.classList.add("hidden");
    loginPasswordEl.value = "";

    loadProfileAvatar();
    updateProfileAvatarDisplays();
    renderSymbolGrid();

    if (activeRoomId) {
        selectRoom(activeRoomId);
    } else if (rooms.length > 0) {
        selectRoom(rooms[0].id);
    }
    showToast("Angemeldet als " + username);
}

/**
 * Verarbeitet das Login- oder Registrierungsformular.
 *
 * @param {Event} event Submit-Ereignis des Login-Formulars
 */
function handleLoginSubmit(event) {
    event.preventDefault();

    const username = loginUsernameEl.value.trim();
    const password = loginPasswordEl.value;
    if (username.length === 0) {
        loginErrorEl.textContent = "Bitte einen Benutzernamen eingeben.";
        loginErrorEl.classList.remove("hidden");
        return;
    }

    const key = username.toLowerCase();
    const accounts = loadAccounts();
    const passwordHash = password.length > 0 ? hashLocalPassword(password) : "";

    if (loginMode === "register") {
        if (accounts[key]) {
            loginErrorEl.textContent = "Dieser Benutzername existiert bereits. Bitte oben auf „Anmelden“ wechseln.";
            loginErrorEl.classList.remove("hidden");
            return;
        }
        accounts[key] = {
            username: username,
            passwordHash: passwordHash,
            avatar: { type: "initials", value: "" }
        };
        saveAccounts(accounts);
        completeLogin(username);
        return;
    }

    const existing = accounts[key];
    if (!existing) {
        // Einfacher Direkteinstieg: unbekannter Name wird direkt als lokaler Account angelegt (S2/S3).
        accounts[key] = {
            username: username,
            passwordHash: passwordHash,
            avatar: { type: "initials", value: "" }
        };
        saveAccounts(accounts);
        completeLogin(username);
        return;
    }
    if (existing.passwordHash && existing.passwordHash !== passwordHash) {
        loginErrorEl.textContent = "Falsches Passwort für „" + existing.username + "“.";
        loginErrorEl.classList.remove("hidden");
        return;
    }

    completeLogin(existing.username);
}

/**
 * Meldet den aktuellen Benutzer ab, schliesst den SSE-Stream und oeffnet das Login-Fenster.
 */
function handleLogout() {
    sessionStorage.removeItem(SESSION_KEY_ACTIVE_USER);
    openLoginOverlay();
    showToast("Abgemeldet");
}

/* ========================================================================= */
/* DESIGN, FARBSCHABLONEN & ANSICHTS-OPTIMIERUNG                             */
/* ========================================================================= */

/**
 * Sucht eine Farbschablonen-Vorlage anhand ihrer ID.
 *
 * @param {string} presetId Kennung der Vorlage
 * @returns {object} Gefundene Vorlage oder Standard-Vorlage
 */
function findPresetById(presetId) {
    for (let i = 0; i < THEME_PRESETS.length; i++) {
        if (THEME_PRESETS[i].id === presetId) {
            return THEME_PRESETS[i];
        }
    }
    return THEME_PRESETS[0];
}

/**
 * Laedt gespeicherte Design- und Farbeinstellungen aus localStorage.
 */
function loadDesignSettings() {
    try {
        const saved = localStorage.getItem(STORAGE_KEY_DESIGN);
        if (saved) {
            const parsed = JSON.parse(saved);
            if (parsed && typeof parsed === "object") {
                designSettings = Object.assign({}, designSettings, parsed);
            }
        }
    } catch (error) {
        // Bei beschaedigten lokalen Daten Standard beibehalten.
    }
}

/**
 * Speichert die aktuellen Design-Einstellungen dauerhaft im localStorage.
 */
function saveDesignSettings() {
    localStorage.setItem(STORAGE_KEY_DESIGN, JSON.stringify(designSettings));
}

/**
 * Wendet aktive Farbschablone, Schriftgroesse und Abstands-Dichte ueber CSS-Variablen an.
 */
function applyDesignSettings() {
    const rootStyle = document.documentElement.style;
    const isDark = document.documentElement.classList.contains("dark");

    let accent = designSettings.accent;
    let ownBubble = designSettings.ownBubble;
    let otherBubble = designSettings.otherBubble;
    let chatBg = designSettings.chatBg;

    // Bei einer Vorlage nutzen wir im Dark Mode passende dunkle Kontrastfarben.
    if (!designSettings.customColors) {
        const preset = findPresetById(designSettings.presetId);
        accent = preset.accent;
        ownBubble = preset.ownBubble;
        otherBubble = isDark ? preset.darkOtherBubble : preset.otherBubble;
        chatBg = isDark ? preset.darkChatBg : preset.chatBg;
    }

    rootStyle.setProperty("--accent", accent);
    rootStyle.setProperty("--accent-hover", accent);
    rootStyle.setProperty("--bg-bubble-own", ownBubble);
    rootStyle.setProperty("--bg-bubble-other", otherBubble);
    rootStyle.setProperty("--bg-chat-area", chatBg);

    let fontSizeCss = "0.875rem";
    if (designSettings.fontSize === "small") {
        fontSizeCss = "0.8125rem";
    } else if (designSettings.fontSize === "large") {
        fontSizeCss = "1rem";
    }
    rootStyle.setProperty("--chat-font-size", fontSizeCss);

    if (designSettings.density === "compact") {
        rootStyle.setProperty("--msg-gap", "8px");
        document.body.classList.add("density-compact");
    } else {
        rootStyle.setProperty("--msg-gap", "14px");
        document.body.classList.remove("density-compact");
    }

    // Eingabefelder im Design-Modal synchron halten.
    colorAccentEl.value = accent;
    colorOwnBubbleEl.value = ownBubble;
    colorOtherBubbleEl.value = otherBubble;
    colorChatBgEl.value = chatBg;
    selectFontSizeEl.value = designSettings.fontSize;
    selectDensityEl.value = designSettings.density;
}

/**
 * Rendert die anklickbaren Farbschablonen-Vorlagen im Design-Modal.
 */
function renderThemePresets() {
    themePresetsEl.textContent = "";
    for (let i = 0; i < THEME_PRESETS.length; i++) {
        const preset = THEME_PRESETS[i];
        const btn = document.createElement("button");
        btn.type = "button";
        const isActive = !designSettings.customColors && designSettings.presetId === preset.id;
        btn.className = isActive ? "preset-btn active" : "preset-btn";

        const swatch = document.createElement("span");
        swatch.className = "preset-swatch";
        swatch.style.backgroundColor = preset.accent;

        const label = document.createElement("span");
        label.textContent = preset.name;

        btn.appendChild(swatch);
        btn.appendChild(label);

        btn.addEventListener("click", function () {
            designSettings.presetId = preset.id;
            designSettings.customColors = false;
            designSettings.accent = preset.accent;
            designSettings.ownBubble = preset.ownBubble;
            designSettings.otherBubble = preset.otherBubble;
            designSettings.chatBg = preset.chatBg;
            saveDesignSettings();
            applyDesignSettings();
            renderThemePresets();
            showToast("Farbschablone „" + preset.name + "“ aktiv");
        });

        themePresetsEl.appendChild(btn);
    }
}

/**
 * Uebernimmt eine benutzerdefinierte Farbe aus einem Color-Picker.
 */
function handleCustomColorChange() {
    designSettings.customColors = true;
    designSettings.accent = colorAccentEl.value;
    designSettings.ownBubble = colorOwnBubbleEl.value;
    designSettings.otherBubble = colorOtherBubbleEl.value;
    designSettings.chatBg = colorChatBgEl.value;
    saveDesignSettings();
    applyDesignSettings();
    renderThemePresets();
}

/**
 * Setzt alle Design- und Farbeinstellungen auf die Standard-Vorlage (Ozean Blau) zurueck.
 */
function resetDesignSettings() {
    const fallback = THEME_PRESETS[0];
    designSettings = {
        presetId: fallback.id,
        customColors: false,
        accent: fallback.accent,
        ownBubble: fallback.ownBubble,
        otherBubble: fallback.otherBubble,
        chatBg: fallback.chatBg,
        fontSize: "normal",
        density: "normal"
    };
    saveDesignSettings();
    applyDesignSettings();
    renderThemePresets();
    showToast("Standard-Design wiederhergestellt");
}

/* ========================================================================= */
/* PROFILBILD: SYMBOLE, INITIALEN ODER KOMPRIMIERTES BILD                    */
/* ========================================================================= */

/**
 * Laedt das gespeicherte eigene Profilbild (pro Account, falls angemeldet) aus localStorage.
 */
function loadProfileAvatar() {
    if (currentUser) {
        const accounts = loadAccounts();
        const account = accounts[currentUser.toLowerCase()];
        if (account && account.avatar && account.avatar.type) {
            profileAvatar = account.avatar;
            return;
        }
    }
    try {
        const saved = localStorage.getItem(STORAGE_KEY_AVATAR);
        if (saved) {
            const parsed = JSON.parse(saved);
            if (parsed && parsed.type) {
                profileAvatar = parsed;
                return;
            }
        }
    } catch (error) {
        // Fallback auf Initialen.
    }
    profileAvatar = { type: "initials", value: "" };
}

/**
 * Speichert das eigene Profilbild direkt am angemeldeten Account in localStorage.
 */
function saveProfileAvatar() {
    if (currentUser) {
        const accounts = loadAccounts();
        const key = currentUser.toLowerCase();
        if (accounts[key]) {
            accounts[key].avatar = profileAvatar;
            saveAccounts(accounts);
            return;
        }
    }
    localStorage.setItem(STORAGE_KEY_AVATAR, JSON.stringify(profileAvatar));
}

/**
 * Befuellt ein Avatar-Element sicher ohne innerHTML (entweder <img>, Symbol oder Initialen).
 *
 * @param {HTMLElement} containerEl Ziel-Element fuer den Avatar
 * @param {object}      avatarData  {type: "initials"|"symbol"|"image", value: string}
 * @param {string}      fallbackName Name fuer Initialen-Fallback
 */
function renderAvatarContent(containerEl, avatarData, fallbackName) {
    containerEl.textContent = "";
    if (avatarData.type === "image" && avatarData.value && avatarData.value.startsWith("data:image/")) {
        const imgEl = document.createElement("img");
        imgEl.className = "avatar-img";
        imgEl.src = avatarData.value;
        imgEl.alt = "Profilbild";
        containerEl.appendChild(imgEl);
        return;
    }
    if (avatarData.type === "symbol" && avatarData.value) {
        containerEl.textContent = avatarData.value;
        return;
    }
    containerEl.textContent = buildInitials(fallbackName);
}

/**
 * Aktualisiert den eigenen Profil-Avatar in der Seitenleiste und in der Modal-Vorschau.
 */
function updateProfileAvatarDisplays() {
    const senderName = getCurrentSender();
    renderAvatarContent(profileAvatarDisplayEl, profileAvatar, senderName);
    renderAvatarContent(avatarModalPreviewEl, profileAvatar, senderName);
}

/**
 * Rendert das Raster der leichtgewichtigen Profil-Symbole im Avatar-Modal.
 */
function renderSymbolGrid() {
    symbolGridEl.textContent = "";
    for (let i = 0; i < PROFILE_SYMBOLS.length; i++) {
        const symbol = PROFILE_SYMBOLS[i];
        const btn = document.createElement("button");
        btn.type = "button";
        const isSelected = profileAvatar.type === "symbol" && profileAvatar.value === symbol;
        btn.className = isSelected ? "symbol-btn active" : "symbol-btn";
        btn.textContent = symbol;

        btn.addEventListener("click", function () {
            profileAvatar = { type: "symbol", value: symbol };
            saveProfileAvatar();
            updateProfileAvatarDisplays();
            renderSymbolGrid();
            renderActiveMessages();
        });

        symbolGridEl.appendChild(btn);
    }
}

/**
 * Verkleinert ein hochgeladenes Bild im Browser ueber ein Canvas auf 96x96 px (JPEG 78 %),
 * damit das Profilbild nur wenige Kilobyte benoetigt und die Performance stabil bleibt.
 *
 * @param {Event} event Change-Ereignis des Datei-Inputs
 */
function handleAvatarFileSelected(event) {
    const files = event.target.files;
    if (!files || files.length === 0) {
        return;
    }

    const file = files[0];
    if (!file.type || !file.type.startsWith("image/")) {
        showToast("Bitte eine gültige Bilddatei wählen.");
        return;
    }

    const reader = new FileReader();
    reader.onload = function () {
        const img = new Image();
        img.onload = function () {
            const size = 96;
            const canvas = document.createElement("canvas");
            canvas.width = size;
            canvas.height = size;
            const ctx = canvas.getContext("2d");

            // Quadratischen Ausschnitt mittig zuschneiden und skalieren.
            const minSide = Math.min(img.width, img.height);
            const sx = (img.width - minSide) / 2;
            const sy = (img.height - minSide) / 2;
            ctx.drawImage(img, sx, sy, minSide, minSide, 0, 0, size, size);

            const compressedDataUrl = canvas.toDataURL("image/jpeg", 0.78);
            profileAvatar = { type: "image", value: compressedDataUrl };
            saveProfileAvatar();
            updateProfileAvatarDisplays();
            renderSymbolGrid();
            renderActiveMessages();
            showToast("Profilbild optimiert und gespeichert");
        };
        img.src = String(reader.result);
    };
    reader.readAsDataURL(file);
    avatarFileInputEl.value = "";
}

/* ========================================================================= */
/* RAEUME, SSE-STREAM, VERLAUF & NACHRICHTEN                                 */
/* ========================================================================= */

/**
 * Laedt die Raumliste aus localStorage (oder die Standard-Raeume) und initialisiert
 * fuer jeden Raum eine leere Nachrichtenliste sowie ein Set zur Duplikat-Erkennung (S5).
 */
function loadRooms() {
    let rawRooms = DEFAULT_ROOMS;
    try {
        const savedJson = localStorage.getItem(STORAGE_KEY_ROOMS);
        if (savedJson) {
            const parsed = JSON.parse(savedJson);
            if (Array.isArray(parsed) && parsed.length > 0) {
                rawRooms = parsed;
            }
        }
    } catch (error) {
        rawRooms = DEFAULT_ROOMS;
    }

    rooms = [];
    for (let i = 0; i < rawRooms.length; i++) {
        const item = rawRooms[i];
        rooms.push({
            id: item.id,
            name: item.name,
            initials: buildInitials(item.name),
            avatarClass: item.avatarClass || AVATAR_CLASSES[i % AVATAR_CLASSES.length],
            messages: [],
            seenIds: new Set(),
            lastEventId: null,
            unread: 0
        });
    }
}

/**
 * Speichert die Raum-Metadaten (ohne Nachrichten) dauerhaft im localStorage.
 */
function saveRoomsMetadata() {
    const compact = [];
    for (let i = 0; i < rooms.length; i++) {
        compact.push({
            id: rooms[i].id,
            name: rooms[i].name,
            avatarClass: rooms[i].avatarClass
        });
    }
    localStorage.setItem(STORAGE_KEY_ROOMS, JSON.stringify(compact));
}

/**
 * Sucht ein Raum-Objekt anhand seiner UUID.
 *
 * @param {string} roomId gesuchte Raum-UUID
 * @returns {object|null} gefundenes Raum-Objekt oder null
 */
function findRoomById(roomId) {
    for (let i = 0; i < rooms.length; i++) {
        if (rooms[i].id === roomId) {
            return rooms[i];
        }
    }
    return null;
}

/**
 * Fuegt eine Nachricht nur dann zum Raum hinzu, wenn ihre ID noch nicht bekannt ist.
 * Diese Pruefung verhindert doppelte Eintraege bei Reconnect mit Last-Event-ID oder
 * gleichzeitigem Laden von Verlauf und Live-Stream (S5).
 *
 * @param {object} room    Zielraum
 * @param {object} message Nachricht im JSON-Vertrag {id, roomId, sender, text, sentAt}
 * @returns {boolean} true, wenn die Nachricht neu war und hinzugefuegt wurde
 */
function addMessageIfNew(room, message) {
    if (!room || !message || !message.id) {
        return false;
    }
    if (room.seenIds.has(message.id)) {
        return false;
    }

    room.seenIds.add(message.id);
    room.messages.push(message);
    room.lastEventId = message.id;
    return true;
}

/**
 * Schliesst einen eventuell noch offenen EventSource-Stream sauber.
 * Muss bei jedem Raumwechsel aufgerufen werden, damit alte Verbindungen keine
 * Ressourcen belegen und keine Nachrichten alter Raeume mehr ankommen (S4).
 */
function closeActiveStream() {
    if (activeEventSource !== null) {
        activeEventSource.close();
        activeEventSource = null;
    }
}

/**
 * Oeffnet einen neuen Server-Sent-Events-Stream fuer den angegebenen Raum ueber das Gateway.
 * Der Browser nutzt bei Verbindungsverlust automatisch den Last-Event-ID-Header zum
 * Wiederaufsetzen nach einem Neustart des chat-service (S5).
 *
 * @param {string} roomId UUID des aktiven Raums
 */
function openRoomStream(roomId) {
    closeActiveStream();
    streamWasDisconnected = false;
    setConnectionState("connecting", "Verbinde mit Live-Stream...");

    const streamUrl = "/stream?roomId=" + encodeURIComponent(roomId);
    const eventSource = new EventSource(streamUrl);
    activeEventSource = eventSource;

    eventSource.onopen = function () {
        if (activeEventSource !== eventSource) {
            return;
        }
        setConnectionState("connected", "Verbunden (Live)");
        hideSendError();

        if (streamWasDisconnected) {
            streamWasDisconnected = false;
            loadRoomHistory(roomId);
        }
    };

    eventSource.onmessage = function (event) {
        if (activeEventSource !== eventSource) {
            return;
        }
        if (!event.data) {
            return;
        }

        try {
            const incoming = JSON.parse(event.data);
            handleIncomingMessage(incoming);
        } catch (parseError) {
            console.warn("Ungueltiges SSE-JSON ignoriert:", parseError);
        }
    };

    eventSource.onerror = function () {
        if (activeEventSource !== eventSource) {
            return;
        }
        streamWasDisconnected = true;
        setConnectionState("connecting", "Verbindung unterbrochen – verbinde neu...");
    };
}

/**
 * Verarbeitet eine ueber SSE eingetroffene Nachricht und haengt sie an den aktiven Raum an.
 *
 * @param {object} message empfangenes MessageDto
 */
function handleIncomingMessage(message) {
    const room = findRoomById(message.roomId);
    if (!room) {
        return;
    }

    const added = addMessageIfNew(room, message);
    if (!added) {
        return;
    }

    if (room.id === activeRoomId) {
        appendMessageToDom(message);
        scrollMessagesToBottom();
    } else {
        room.unread += 1;
    }

    renderRoomList();
}

/**
 * Laedt den bisherigen Nachrichtenverlauf eines Raums ueber GET /api/messages.
 *
 * @param {string} roomId UUID des Raums
 */
async function loadRoomHistory(roomId) {
    const room = findRoomById(roomId);
    if (!room) {
        return;
    }

    const url = "/api/messages?roomId=" + encodeURIComponent(roomId) + "&limit=100";
    try {
        const response = await fetch(url);
        if (!response.ok) {
            return;
        }

        const history = await response.json();
        if (!Array.isArray(history)) {
            return;
        }

        let anyAdded = false;
        for (let i = 0; i < history.length; i++) {
            if (addMessageIfNew(room, history[i])) {
                anyAdded = true;
            }
        }

        if (room.id === activeRoomId && anyAdded) {
            renderActiveMessages();
        }
        renderRoomList();
    } catch (networkError) {
        console.warn("Verlauf konnte nicht geladen werden:", networkError);
    }
}

/**
 * Sendet eine neue Nachricht ueber POST /api/messages an den chat-service.
 * Wichtig fuer S7: Das Eingabefeld wird NUR geleert, wenn der Server mit Erfolg antwortet.
 * Schlaegt das Senden fehl, bleibt der Text im Eingabefeld stehen, damit nichts verloren geht.
 *
 * @param {Event} event Submit-Ereignis des Formulars
 */
async function sendMessage(event) {
    event.preventDefault();

    const text = messageInputEl.value.trim();
    if (text.length === 0 || !activeRoomId) {
        return;
    }

    const sender = getCurrentSender();
    const payload = {
        roomId: activeRoomId,
        sender: sender,
        text: text
    };

    sendBtnEl.disabled = true;

    try {
        const response = await fetch("/api/messages", {
            method: "POST",
            headers: {
                "Content-Type": "application/json"
            },
            body: JSON.stringify(payload)
        });

        if (!response.ok) {
            // S7: Eingabefeld absichtlich NICHT leeren, damit der Text erhalten bleibt.
            showSendError("Nachricht konnte nicht gesendet werden (HTTP " + response.status + "). Dein Text bleibt erhalten.");
            showToast("Senden fehlgeschlagen");
            return;
        }

        const savedMessage = await response.json();

        // Erst nach erfolgreichem POST das Eingabefeld leeren und Fehler ausblenden.
        messageInputEl.value = "";
        hideSendError();
        handleIncomingMessage(savedMessage);
    } catch (networkError) {
        // S7: Bei Netzwerk- oder Serverausfall bleibt der Text im Eingabefeld stehen.
        showSendError("Server nicht erreichbar. Dein Text bleibt im Eingabefeld – bitte später erneut senden.");
        showToast("Keine Verbindung zum Server");
    } finally {
        sendBtnEl.disabled = false;
        messageInputEl.focus();
    }
}

/**
 * Erzeugt ein einzelnes DOM-Element fuer eine Chat-Nachricht inklusive Avatar.
 * Sicherheitsregel (S6 / XSS-Schutz): Benutzerdaten (sender und text) werden
 * ausschliesslich ueber .textContent eingefuegt und NIEMALS als HTML geparst.
 *
 * @param {object} message die anzuzeigende Nachricht
 * @returns {HTMLElement} fertiges DOM-Element der Nachrichtenzeile
 */
function createMessageElement(message) {
    const isOwn = message.sender === getCurrentSender();

    const rowEl = document.createElement("div");
    rowEl.className = isOwn ? "message-row own" : "message-row other";
    rowEl.setAttribute("data-message-id", message.id);

    const avatarEl = document.createElement("div");
    if (isOwn) {
        avatarEl.className = "msg-avatar avatar-blue";
        renderAvatarContent(avatarEl, profileAvatar, message.sender);
    } else {
        avatarEl.className = "msg-avatar " + pickAvatarClassForName(message.sender || "?");
        avatarEl.textContent = buildInitials(message.sender || "?");
    }

    const groupEl = document.createElement("div");
    groupEl.className = "message-group";

    if (!isOwn) {
        const senderEl = document.createElement("span");
        senderEl.className = "message-sender";
        senderEl.textContent = message.sender;
        groupEl.appendChild(senderEl);
    }

    const bubbleEl = document.createElement("div");
    bubbleEl.className = "message-bubble";
    // XSS-Schutz (S6): textContent stellt fremden Text immer als reinen Text dar, nie als HTML.
    bubbleEl.textContent = message.text;
    groupEl.appendChild(bubbleEl);

    const timeEl = document.createElement("span");
    timeEl.className = "message-time";
    timeEl.textContent = formatTime(message.sentAt);
    groupEl.appendChild(timeEl);

    if (isOwn) {
        rowEl.appendChild(groupEl);
        rowEl.appendChild(avatarEl);
    } else {
        rowEl.appendChild(avatarEl);
        rowEl.appendChild(groupEl);
    }

    return rowEl;
}

/**
 * Haengt genau eine neue Nachricht an die laufende Ansicht an (entfernt ggf. den Leer-Hinweis).
 *
 * @param {object} message die neue Nachricht
 */
function appendMessageToDom(message) {
    const emptyEl = messagesListEl.querySelector(".empty-state");
    if (emptyEl) {
        emptyEl.remove();
    }
    const element = createMessageElement(message);
    messagesListEl.appendChild(element);
}

/**
 * Baut alle Nachrichten des aktuell ausgewaehlten Raums neu im DOM auf.
 */
function renderActiveMessages() {
    const room = findRoomById(activeRoomId);
    messagesListEl.textContent = "";

    if (!room) {
        return;
    }

    if (room.messages.length === 0) {
        const emptyEl = document.createElement("p");
        emptyEl.className = "empty-state";
        emptyEl.textContent = "Noch keine Nachrichten in „" + room.name + "“. Schreib die erste Nachricht!";
        messagesListEl.appendChild(emptyEl);
        return;
    }

    for (let i = 0; i < room.messages.length; i++) {
        const element = createMessageElement(room.messages[i]);
        messagesListEl.appendChild(element);
    }

    scrollMessagesToBottom();
}

/**
 * Scrollt den Nachrichtenbereich automatisch bis zur neuesten Nachricht nach unten.
 */
function scrollMessagesToBottom() {
    messagesContainerEl.scrollTop = messagesContainerEl.scrollHeight;
}

/**
 * Rendert die linke Raumliste gefiltert nach Suchbegriff — komplett ohne innerHTML
 * fuer Benutzereingaben (XSS-sicher).
 */
function renderRoomList() {
    roomListEl.textContent = "";
    const query = searchQuery.trim().toLowerCase();
    let visibleCount = 0;

    for (let i = 0; i < rooms.length; i++) {
        const room = rooms[i];
        const lastMsg = room.messages.length > 0 ? room.messages[room.messages.length - 1] : null;
        const preview = lastMsg ? (lastMsg.sender + ": " + lastMsg.text) : "Noch keine Nachrichten";

        if (query.length > 0) {
            const matchesName = room.name.toLowerCase().includes(query);
            const matchesPreview = preview.toLowerCase().includes(query);
            if (!matchesName && !matchesPreview) {
                continue;
            }
        }

        visibleCount += 1;

        const buttonEl = document.createElement("button");
        buttonEl.type = "button";
        buttonEl.className = room.id === activeRoomId ? "room-item active" : "room-item";
        buttonEl.setAttribute("data-room-id", room.id);

        const avatarEl = document.createElement("div");
        avatarEl.className = "avatar " + room.avatarClass;
        avatarEl.textContent = room.initials;

        const bodyEl = document.createElement("div");
        bodyEl.className = "room-item-body";

        const topRowEl = document.createElement("div");
        topRowEl.className = "room-item-top";

        const nameEl = document.createElement("span");
        nameEl.className = "room-item-name";
        nameEl.textContent = room.name;

        const timeEl = document.createElement("span");
        timeEl.className = "room-item-time";
        timeEl.textContent = lastMsg ? formatTime(lastMsg.sentAt) : "";

        topRowEl.appendChild(nameEl);
        topRowEl.appendChild(timeEl);

        const bottomRowEl = document.createElement("div");
        bottomRowEl.className = "room-item-bottom";

        const previewEl = document.createElement("p");
        previewEl.className = "room-item-preview";
        previewEl.textContent = preview;
        bottomRowEl.appendChild(previewEl);

        if (room.unread > 0) {
            const badgeEl = document.createElement("span");
            badgeEl.className = "unread-badge";
            badgeEl.textContent = String(room.unread);
            bottomRowEl.appendChild(badgeEl);
        }

        bodyEl.appendChild(topRowEl);
        bodyEl.appendChild(bottomRowEl);
        buttonEl.appendChild(avatarEl);
        buttonEl.appendChild(bodyEl);

        buttonEl.addEventListener("click", function () {
            selectRoom(room.id);
        });

        roomListEl.appendChild(buttonEl);
    }

    if (visibleCount === 0) {
        const emptyEl = document.createElement("div");
        emptyEl.className = "room-list-empty";
        emptyEl.textContent = "Keine Räume gefunden.";
        roomListEl.appendChild(emptyEl);
    }
}

/**
 * Wechselt in einen anderen Chat-Raum: schliesst den alten SSE-Stream (S4),
 * aktualisiert Kopfzeile & Verlauf und oeffnet den neuen Stream.
 *
 * @param {string} roomId UUID des gewuenschten Raums
 */
function selectRoom(roomId) {
    const room = findRoomById(roomId);
    if (!room) {
        return;
    }

    activeRoomId = room.id;
    room.unread = 0;

    activeAvatarEl.textContent = room.initials;
    activeAvatarEl.className = "avatar " + room.avatarClass;
    activeRoomNameEl.textContent = room.name;
    hideSendError();

    renderRoomList();
    renderActiveMessages();

    // Alten SSE-Stream schliessen und neuen Stream fuer diesen Raum oeffnen (S4).
    openRoomStream(room.id);
    loadRoomHistory(room.id);

    if (window.innerWidth < 768) {
        document.body.classList.add("mobile-chat-open");
    }

    messageInputEl.focus();
}

/**
 * Oeffnet das Modal zum Erstellen eines neuen Raums oder Beitreten per UUID.
 */
function openNewRoomModal() {
    newRoomNameInputEl.value = "";
    newRoomIdInputEl.value = "";
    newRoomModalEl.classList.remove("hidden");
    setTimeout(function () {
        newRoomNameInputEl.focus();
    }, 30);
}

/**
 * Schliesst das Raum-Modal wieder.
 */
function closeNewRoomModal() {
    newRoomModalEl.classList.add("hidden");
}

/**
 * Legt einen neuen Raum an (oder oeffnet einen bestehenden Raum ueber seine UUID).
 *
 * @param {Event} event Submit-Ereignis des Modal-Formulars
 */
function handleCreateRoom(event) {
    event.preventDefault();

    const name = newRoomNameInputEl.value.trim();
    const customId = newRoomIdInputEl.value.trim();
    if (name.length === 0) {
        return;
    }

    let roomId = generateUuid();
    if (customId.length > 0) {
        if (!isValidUuid(customId)) {
            showToast("Bitte eine gültige UUID eingeben oder Feld leer lassen.");
            return;
        }
        roomId = customId.toLowerCase();
    }

    const existing = findRoomById(roomId);
    if (existing) {
        closeNewRoomModal();
        selectRoom(existing.id);
        showToast("Raum „" + existing.name + "“ geöffnet");
        return;
    }

    const newRoom = {
        id: roomId,
        name: name,
        initials: buildInitials(name),
        avatarClass: AVATAR_CLASSES[rooms.length % AVATAR_CLASSES.length],
        messages: [],
        seenIds: new Set(),
        lastEventId: null,
        unread: 0
    };

    rooms.unshift(newRoom);
    saveRoomsMetadata();
    closeNewRoomModal();
    selectRoom(newRoom.id);
    showToast("Raum „" + name + "“ erstellt");
}

/**
 * Schaltet zwischen Hell- und Dunkelmodus um, merkt sich die Auswahl und passt die Vorlage an.
 */
function toggleTheme() {
    const isDark = document.documentElement.classList.toggle("dark");
    localStorage.setItem(STORAGE_KEY_THEME, isDark ? "dark" : "light");
    applyDesignSettings();
}

/**
 * Wendet beim Seitenstart das gespeicherte Farbschema an.
 */
function initializeTheme() {
    const saved = localStorage.getItem(STORAGE_KEY_THEME);
    if (saved === "dark") {
        document.documentElement.classList.add("dark");
    }
}

/**
 * Kopiert die UUID des aktuellen Raums in die Zwischenablage, damit ein zweites
 * Browserfenster demselben Raum beitreten kann.
 */
async function copyActiveRoomId() {
    if (!activeRoomId) {
        return;
    }
    try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
            await navigator.clipboard.writeText(activeRoomId);
            showToast("Raum-ID kopiert: " + activeRoomId);
        } else {
            showToast("Raum-ID: " + activeRoomId);
        }
    } catch (error) {
        showToast("Raum-ID: " + activeRoomId);
    }
}

/**
 * Verdrahtet alle Event-Listener und startet die Chat-Anwendung.
 */
function initializeApp() {
    initializeTheme();
    loadDesignSettings();
    applyDesignSettings();
    renderThemePresets();
    loadRooms();

    // Login- und Logout-Events
    tabLoginBtn.addEventListener("click", function () {
        setLoginMode("login");
    });
    tabRegisterBtn.addEventListener("click", function () {
        setLoginMode("register");
    });
    loginFormEl.addEventListener("submit", handleLoginSubmit);
    logoutBtn.addEventListener("click", handleLogout);

    searchInputEl.addEventListener("input", function (event) {
        searchQuery = event.target.value;
        renderRoomList();
    });

    messageFormEl.addEventListener("submit", sendMessage);
    themeToggleBtn.addEventListener("click", toggleTheme);

    // Design-Modal Events
    designBtn.addEventListener("click", function () {
        renderThemePresets();
        designModalEl.classList.remove("hidden");
    });
    closeDesignBtn.addEventListener("click", function () {
        designModalEl.classList.add("hidden");
    });
    doneDesignBtn.addEventListener("click", function () {
        designModalEl.classList.add("hidden");
    });
    designModalEl.addEventListener("click", function (event) {
        if (event.target === designModalEl) {
            designModalEl.classList.add("hidden");
        }
    });
    resetDesignBtn.addEventListener("click", resetDesignSettings);
    colorAccentEl.addEventListener("input", handleCustomColorChange);
    colorOwnBubbleEl.addEventListener("input", handleCustomColorChange);
    colorOtherBubbleEl.addEventListener("input", handleCustomColorChange);
    colorChatBgEl.addEventListener("input", handleCustomColorChange);
    selectFontSizeEl.addEventListener("change", function () {
        designSettings.fontSize = selectFontSizeEl.value;
        saveDesignSettings();
        applyDesignSettings();
    });
    selectDensityEl.addEventListener("change", function () {
        designSettings.density = selectDensityEl.value;
        saveDesignSettings();
        applyDesignSettings();
    });

    // Avatar-Modal Events
    profileAvatarBtn.addEventListener("click", function () {
        updateProfileAvatarDisplays();
        renderSymbolGrid();
        avatarModalEl.classList.remove("hidden");
    });
    closeAvatarBtn.addEventListener("click", function () {
        avatarModalEl.classList.add("hidden");
    });
    doneAvatarBtn.addEventListener("click", function () {
        avatarModalEl.classList.add("hidden");
    });
    avatarModalEl.addEventListener("click", function (event) {
        if (event.target === avatarModalEl) {
            avatarModalEl.classList.add("hidden");
        }
    });
    avatarFileInputEl.addEventListener("change", handleAvatarFileSelected);
    avatarInitialsBtn.addEventListener("click", function () {
        profileAvatar = { type: "initials", value: "" };
        saveProfileAvatar();
        updateProfileAvatarDisplays();
        renderSymbolGrid();
        renderActiveMessages();
        showToast("Initialen als Profilbild aktiv");
    });

    // Raum- und Verbindungs-Events
    newRoomBtn.addEventListener("click", openNewRoomModal);
    closeModalBtn.addEventListener("click", closeNewRoomModal);
    cancelModalBtn.addEventListener("click", closeNewRoomModal);
    newRoomFormEl.addEventListener("submit", handleCreateRoom);
    copyRoomIdBtn.addEventListener("click", copyActiveRoomId);
    reconnectBtn.addEventListener("click", function () {
        if (activeRoomId) {
            openRoomStream(activeRoomId);
            loadRoomHistory(activeRoomId);
            showToast("Verbindung wird neu aufgebaut...");
        }
    });

    infoBtn.addEventListener("click", function () {
        const room = findRoomById(activeRoomId);
        if (room) {
            showToast(room.name + " · " + room.id);
        }
    });

    newRoomModalEl.addEventListener("click", function (event) {
        if (event.target === newRoomModalEl) {
            closeNewRoomModal();
        }
    });

    backToListBtn.addEventListener("click", function () {
        document.body.classList.remove("mobile-chat-open");
    });

    window.addEventListener("resize", function () {
        if (window.innerWidth >= 768) {
            document.body.classList.remove("mobile-chat-open");
        }
    });

    // Beim Verlassen der Seite den offenen SSE-Stream sauber beenden.
    window.addEventListener("beforeunload", closeActiveStream);

    // Raumliste im Hintergrund rendern und beim Oeffnen der Seite immer das Login-Popup zeigen.
    renderRoomList();
    openLoginOverlay();
}

if (typeof window !== "undefined" && typeof document !== "undefined") {
    initializeApp();
}

// Exporte fuer automatisierte Frontend-Tests mit "node --test" (ohne Browser-Ausfuehrung).
if (typeof module !== "undefined" && module.exports) {
    module.exports = {
        addMessageIfNew: addMessageIfNew,
        createMessageElement: createMessageElement,
        closeActiveStream: closeActiveStream,
        openRoomStream: openRoomStream,
        sendMessage: sendMessage,
        setCurrentUserForTest: function (name) {
            currentUser = name;
        },
        setActiveRoomForTest: function (roomId) {
            activeRoomId = roomId;
        },
        getActiveEventSourceForTest: function () {
            return activeEventSource;
        }
    };
}
