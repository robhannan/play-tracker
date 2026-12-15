# play-tracker Mac agent. `make build` / `make test` are safe anywhere; `make install` / `uninstall` / `purge` change
# the user's Mac (LaunchAgent, files in Application Support): run them only on purpose.
LABEL    := io.github.robhannan.play-tracker
SUPPORT  := $(HOME)/Library/Application Support/play-tracker
BIN_DIR  := $(SUPPORT)/bin
BIN      := $(BIN_DIR)/play-tracker-agent
PLIST    := $(HOME)/Library/LaunchAgents/$(LABEL).plist
LOG      := $(HOME)/Library/Logs/play-tracker-agent.log
DOMAIN   := gui/$(shell id -u)

.PHONY: build test install uninstall purge

build:
	swift build -c release

test:
	swift test

# Release build, copy to $(BIN), ad-hoc sign it (a stable identity for the macOS local-network prompt), write the
# LaunchAgent (RunAtLoad, KeepAlive) and bootstrap it. Spool and config are never touched here.
install: build
	mkdir -p "$(BIN_DIR)" "$(HOME)/Library/LaunchAgents" "$(HOME)/Library/Logs"
	-launchctl bootout $(DOMAIN)/$(LABEL) 2>/dev/null
	cp "$$(swift build -c release --show-bin-path)/play-tracker-agent" "$(BIN)"
	chmod 755 "$(BIN)"
	codesign --force --sign - "$(BIN)"
	sed -e 's|@BIN@|$(BIN)|g' -e 's|@LOG@|$(LOG)|g' $(LABEL).plist.in > "$(PLIST)"
	plutil -lint "$(PLIST)"
	launchctl bootstrap $(DOMAIN) "$(PLIST)"
	@echo "installed. Put the receiver token in the Keychain with tools/set-mac-agent-token (needs the SHIELD)."

# Stops the agent, removes the LaunchAgent and the binary. Keeps spool.jsonl, config.json and backups (see purge).
uninstall:
	-launchctl bootout $(DOMAIN)/$(LABEL) 2>/dev/null
	rm -f "$(PLIST)" "$(BIN)"
	-rmdir "$(BIN_DIR)" 2>/dev/null
	@echo "uninstalled; spool and config kept in $(SUPPORT). 'make purge' removes them and the Keychain token."

# Uninstall, then delete spool, config, backups and the Keychain token.
purge: uninstall
	rm -rf "$(SUPPORT)" "$(LOG)"
	swift ../tools/keychain.swift delete receiver.token
