#!/data/data/com.termux/files/usr/bin/bash
# Mobile Agent: set up llama.cpp in Termux and start an OpenAI-compatible server on 127.0.0.1:8080.
#   bash setup-llamacpp.sh <model-key> <path-to-model.gguf> [context-tokens]
# The Mobile Agent app downloads the model itself and passes its path (no curl needed).
set -u
KEY="${1:-local}"
MODEL="${2:-}"
CTX="${3:-16384}"
STATE="$HOME/.mobileagent"
mkdir -p "$STATE"
say() { echo "[llama] $*"; }
export DEBIAN_FRONTEND=noninteractive

# A binary is broken when Android's linker cannot load it (half-upgraded Termux libraries).
broken() { "$1" --version 2>&1 | grep -qiE "CANNOT LINK|cannot locate symbol|library .* not found"; }

repair() {
  say "Repairing Termux packages (full upgrade, a few minutes)..."
  apt-get update -y >/dev/null 2>&1
  yes | apt-get -y -o Dpkg::Options::=--force-confnew full-upgrade >/dev/null 2>&1
  yes | apt-get -y -o Dpkg::Options::=--force-confnew install --reinstall openssl libcurl curl >/dev/null 2>&1 || true
}

[ -n "$MODEL" ] && [ -s "$MODEL" ] || { say "FAILED: model file not found: $MODEL"; exit 1; }

if command -v llama-server >/dev/null 2>&1 && broken llama-server; then repair; fi

if ! command -v llama-server >/dev/null 2>&1; then
  say "Installing llama.cpp from Termux packages..."
  apt-get update -y >/dev/null 2>&1
  yes | apt-get -y -o Dpkg::Options::=--force-confnew full-upgrade >/dev/null 2>&1
  yes | apt-get -y install llama-cpp >/dev/null 2>&1 || true
fi

if ! command -v llama-server >/dev/null 2>&1; then
  say "Package not available. Building llama.cpp from source (10-30 minutes)..."
  yes | apt-get -y install git cmake clang make >/dev/null 2>&1
  rm -rf "$STATE/llama.cpp"
  git clone --depth 1 https://github.com/ggml-org/llama.cpp "$STATE/llama.cpp" >/dev/null 2>&1 || { say "FAILED: git clone"; exit 1; }
  cd "$STATE/llama.cpp" || exit 1
  cmake -B build -DLLAMA_CURL=OFF -DGGML_OPENMP=OFF -DLLAMA_BUILD_TESTS=OFF >/dev/null 2>&1 || { say "FAILED: cmake"; exit 1; }
  cmake --build build -j4 --target llama-server >/dev/null 2>&1 || { say "FAILED: build"; exit 1; }
  cp build/bin/llama-server "$PREFIX/bin/" && chmod 755 "$PREFIX/bin/llama-server"
fi

if broken llama-server; then repair; fi
if broken llama-server; then
  say "FAILED: llama-server still cannot start:"
  llama-server --version 2>&1 | head -n 3
  say "Open Termux and run: pkg upgrade -y   then try again."
  exit 1
fi
say "llama-server ok: $(llama-server --version 2>&1 | grep -i version | head -n 1)"
say "model: $MODEL"

THREADS=$(nproc 2>/dev/null || echo 4); [ "$THREADS" -gt 6 ] && THREADS=6
# Only pass options this llama-server build knows (they change between versions).
HELP="$(llama-server --help 2>&1)"
has() { printf '%s' "$HELP" | grep -qE -- "(^|[[:space:],])$1([[:space:],=]|$)"; }
OPTS="--host 127.0.0.1 --port 8080 -c $CTX -t $THREADS"
has "--alias" && OPTS="$OPTS --alias $KEY"
has "--jinja" && OPTS="$OPTS --jinja"
# 8-bit K cache: about 25% less memory for the context, works without flash attention
has "--cache-type-k" && OPTS="$OPTS --cache-type-k q8_0"
say "options: $OPTS"
cat > "$STATE/llama-start.sh" <<START
#!/data/data/com.termux/files/usr/bin/bash
if (exec 3<>/dev/tcp/127.0.0.1/8080) 2>/dev/null; then echo "already running"; exit 0; fi
nohup llama-server -m "$MODEL" $OPTS > "$STATE/llama.log" 2>&1 &
echo "starting"
START
chmod 755 "$STATE/llama-start.sh"
cat > "$STATE/llama-stop.sh" <<'STOP'
#!/data/data/com.termux/files/usr/bin/bash
pkill -f llama-server && echo stopped || echo "not running"
STOP
chmod 755 "$STATE/llama-stop.sh"

pkill -f llama-server >/dev/null 2>&1
sleep 1
bash "$STATE/llama-start.sh" >/dev/null
for i in $(seq 1 30); do
  if (exec 3<>/dev/tcp/127.0.0.1/8080) 2>/dev/null; then
    say "LLAMA STARTED model=$KEY"
    exit 0
  fi
  if ! pgrep -f llama-server >/dev/null 2>&1; then break; fi
  sleep 2
done
say "FAILED: server did not start. Last log lines:"
tail -n 15 "$STATE/llama.log"
exit 1
