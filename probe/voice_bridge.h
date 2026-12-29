#pragma once

#include "realtime_session.h"

#include <windows.h>
#include <audioclient.h>

#include <functional>
#include <string_view>

struct BridgeLog
{
    std::function<void(std::string_view topic, std::string_view text)> write;
};

enum class BridgeEnd
{
    Stopped,        // keepRunning() became false
    EndedByAi,      // the AI said goodbye and asked to hang up; its last words have been played
    ConnectionLost, // the AI is gone
};

// Carries a conversation between two audio devices and the AI until keepRunning() is false or the
// AI connection ends. Both clients must be initialized with kRealtimeSampleRate, mono, 16-bit and
// not yet started. The AI speaks first.
BridgeEnd RunVoiceBridge(IAudioClient* captureClient, IAudioClient* renderClient, RealtimeSession& session,
                         std::function<bool()> const& keepRunning, BridgeLog const& log);
