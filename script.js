// ======================================
// JARVIS AI ASSISTANT
// FRONTEND JAVASCRIPT (v2.1)
// ======================================

const JAVA_BACKEND = "http://127.0.0.1:8080";

// HTML Elements
const startBtn = document.getElementById("startBtn");
const sendBtn = document.getElementById("sendBtn");
const shareBtn = document.getElementById("shareBtn");
const clientModeBtn = document.getElementById("clientModeBtn");
const screenPreview = document.getElementById("screenPreview");

const userInput = document.getElementById("userInput");
const statusText = document.querySelector(".status");
const messageText = document.querySelector(".message");
const chatBox = document.getElementById("chatBox");

let isClientMode = false;
let screenStream = null;


// ======================================
// TEXT TO SPEECH
// ======================================

function speak(text) {
    if (!("speechSynthesis" in window)) {
        return;
    }

    window.speechSynthesis.cancel();

    const cleanText = text.replace(/[*_`#]/g, "");
    const speech = new SpeechSynthesisUtterance(cleanText);

    speech.lang = "en-US";
    speech.rate = 1;
    speech.pitch = 1;

    window.speechSynthesis.speak(speech);
}


// ======================================
// STATUS & CHAT UI
// ======================================

function updateStatus(message) {
    statusText.textContent = message;
    console.log("JARVIS:", message);
}

function addMessage(message, sender) {
    const div = document.createElement("div");
    div.className = sender === "user" ? "user-message" : "bot-message";
    div.textContent = message;

    chatBox.appendChild(div);
    chatBox.scrollTop = chatBox.scrollHeight;
}


// ======================================
// SCREEN CAPTURE HELPER
// ======================================

function captureScreenFrame() {
    if (!screenStream || screenPreview.videoWidth === 0) {
        return null;
    }
    const canvas = document.createElement("canvas");
    canvas.width = Math.min(screenPreview.videoWidth, 1280);
    canvas.height = Math.round(
        (screenPreview.videoHeight / screenPreview.videoWidth) * canvas.width
    );
    const ctx = canvas.getContext("2d");
    ctx.drawImage(screenPreview, 0, 0, canvas.width, canvas.height);
    return canvas.toDataURL("image/jpeg", 0.7).split(",")[1];
}


// ======================================
// GEMINI AI CONNECTION
// ======================================

async function askGemini(message) {
    updateStatus("JARVIS THINKING...");
    addMessage("Thinking...", "bot");
    const loadingMessage = chatBox.lastElementChild;

    const imageBase64 = captureScreenFrame();

    try {
        const response = await fetch(`${JAVA_BACKEND}/api/chat`, {
            method: "POST",
            headers: {
                "Content-Type": "application/json"
            },
            body: JSON.stringify({
                message,
                clientMode: isClientMode,
                imageBase64: imageBase64 || ""
            })
        });

        const data = await response.json();

        if (!response.ok) {
            throw new Error(data.error || "AI request failed");
        }

        loadingMessage.textContent = data.reply;
        updateStatus("JARVIS SYSTEM ONLINE");
        messageText.textContent = "Response received.";
        speak(data.reply);

        if (data.actionUrl) {
            window.open(data.actionUrl, "_blank");
        }
    } catch (error) {
        console.error("Gemini Error:", error);
        updateStatus("CONNECTION ERROR");
        loadingMessage.textContent = "Sorry, " + error.message;
        speak("Sorry, something went wrong.");
    }
}


// ======================================
// INSTANT LOCAL COMMANDS
// ======================================

function handleLocalCommand(command) {
    if (command === "hello" || command === "hey jarvis") {
        const greeting = isClientMode
            ? "Hello! How can I assist you today?"
            : "Hello Sir! How can I help you?";
        speak(greeting);
        addMessage(greeting, "bot");
        return true;
    }

    if (command === "open google") {
        speak("Opening Google.");
        window.open("https://www.google.com", "_blank");
        return true;
    }

    if (command === "open youtube") {
        speak("Opening YouTube.");
        window.open("https://www.youtube.com", "_blank");
        return true;
    }

    if (command.includes("time")) {
        const time = new Date().toLocaleTimeString();
        speak("The current time is " + time);
        addMessage("Current time: " + time, "bot");
        return true;
    }

    if (command.includes("date")) {
        const date = new Date().toLocaleDateString("en-IN");
        speak("Today's date is " + date);
        addMessage("Today's date: " + date, "bot");
        return true;
    }

    return false;
}


// ======================================
// PROCESS USER MESSAGE
// ======================================

async function processMessage(message) {
    if (!message.trim()) {
        return;
    }

    addMessage(message, "user");
    messageText.textContent = "You said: " + message;

    const handled = handleLocalCommand(message.toLowerCase());
    if (handled) {
        return;
    }

    await askGemini(message);
}


// ======================================
// BUTTONS & INPUT EVENTS
// ======================================

sendBtn.addEventListener("click", async function () {
    const message = userInput.value.trim();
    if (!message) return;
    userInput.value = "";
    await processMessage(message);
});

userInput.addEventListener("keydown", function (event) {
    if (event.key === "Enter") {
        sendBtn.click();
    }
});

clientModeBtn.addEventListener("click", () => {
    isClientMode = !isClientMode;
    clientModeBtn.textContent = isClientMode ? "🤝 CLIENT MODE: ON" : "🤝 CLIENT MODE: OFF";
    clientModeBtn.style.borderColor = isClientMode ? "#00ff88" : "#00eaff";

    const intro = isClientMode
        ? "Client Mode activated. Hello, I am JARVIS, representing my developer. How may I assist you today?"
        : "Personal Mode restored. Welcome back, Sir.";

    addMessage(intro, "bot");
    speak(intro);
});

shareBtn.addEventListener("click", async () => {
    if (screenStream) {
        screenStream.getTracks().forEach(track => track.stop());
        screenStream = null;
        screenPreview.style.display = "none";
        shareBtn.textContent = "🖥️ SHARE SCREEN";
        updateStatus("SCREEN SHARE STOPPED");
        return;
    }

    try {
        screenStream = await navigator.mediaDevices.getDisplayMedia({ video: true });
        screenPreview.srcObject = screenStream;
        screenPreview.style.display = "block";
        shareBtn.textContent = "🛑 STOP SHARING";
        updateStatus("SCREEN SHARING ACTIVE");
        speak("Screen sharing is now active.");

        screenStream.getVideoTracks()[0].onended = () => {
            screenPreview.style.display = "none";
            shareBtn.textContent = "🖥️ SHARE SCREEN";
            screenStream = null;
        };
    } catch (err) {
        console.error("Screen share error:", err);
        updateStatus("SCREEN SHARE CANCELLED");
    }
});


// ======================================
// VOICE RECOGNITION
// ======================================

const SpeechRecognition =
    window.SpeechRecognition || window.webkitSpeechRecognition;

let recognition;
let isListening = false;

if (SpeechRecognition) {
    recognition = new SpeechRecognition();
    recognition.lang = "en-US";
    recognition.continuous = false;
    recognition.interimResults = false;

    recognition.onstart = function () {
        isListening = true;
        updateStatus("LISTENING...");
        messageText.textContent = "Speak your command.";
    };

    recognition.onresult = function (event) {
        const command = event.results[0][0].transcript.toLowerCase().trim();
        console.log("Recognized:", command);
        processMessage(command);
    };

    recognition.onerror = function (event) {
        isListening = false;
        updateStatus("VOICE ERROR: " + event.error);
        if (event.error === "not-allowed") {
            speak("Please allow microphone access.");
        }
    };

    recognition.onend = function () {
        isListening = false;
        if (statusText.textContent === "LISTENING...") {
            updateStatus("JARVIS SYSTEM ONLINE");
        }
    };

    startBtn.addEventListener("click", function () {
        if (!isListening) {
            try {
                recognition.start();
            } catch (error) {
                console.error(error);
            }
        }
    });
} else {
    updateStatus("Speech recognition not supported. Use Chrome.");
}

console.log("JARVIS v2.1 Loaded Successfully.");