#pragma once

#include <winrt/Windows.Data.Json.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Networking.Sockets.h>
#include <winrt/Windows.Storage.Streams.h>

#include <chrono>
#include <cstdint>
#include <memory>
#include <optional>
#include <span>
#include <string>
#include <string_view>
#include <vector>

// Audio in both directions is mono 16-bit PCM at this rate.
inline constexpr uint32_t kRealtimeSampleRate = 24000;

// OPENAI_API_KEY from the process, or else from the user's saved environment variables, because a
// terminal opened earlier does not see a variable that was added later. Never log the value.
std::optional<winrt::hstring> LoadOpenAiApiKey();

struct RealtimeEvent
{
    enum class Kind
    {
        CallerSpeechStarted, // the other side started talking: stop playing
        Audio,               // speech to play
        Transcript,          // what the AI said, as text
        ResponseDone,        // one answer finished; carries its estimated price
        EndCallRequested,    // the AI decided that the conversation is over; answer with SayGoodbye
        Error,
        Closed,
    };
    Kind kind;
    std::string itemId; // for EndCallRequested: the id to pass to SayGoodbye
    int contentIndex = 0;
    std::vector<int16_t> samples;
    std::string text;
    double costUsd = 0.0;
};

// One conversation with the OpenAI Realtime API over a WebSocket. Call all methods from one thread.
class RealtimeSession
{
public:
    RealtimeSession(winrt::hstring const& apiKey, winrt::hstring const& instructions);
    ~RealtimeSession();
    RealtimeSession(RealtimeSession const&) = delete;
    RealtimeSession& operator=(RealtimeSession const&) = delete;

    // Opens the connection and applies the settings. Throws winrt::hresult_error on failure.
    void Connect(std::chrono::seconds timeout);

    void SendAudio(std::span<int16_t const> samples);
    // Lets the AI speak first instead of waiting for the other side.
    void RequestResponse();
    // Answers EndCallRequested: the AI speaks one last goodbye. The next ResponseDone finishes it.
    // Left to itself, the AI sometimes hangs up without a word.
    void SayGoodbye(std::string_view callId);
    // Tells the AI how much of an interrupted answer was actually heard.
    void Truncate(std::string_view itemId, int contentIndex, uint64_t playedMs);

    std::optional<RealtimeEvent> NextEvent();

private:
    struct State; // shared with the network callbacks, which may outlive this object briefly

    void Send(winrt::Windows::Data::Json::JsonObject const& message);

    winrt::hstring m_instructions;
    std::shared_ptr<State> m_state;
    winrt::Windows::Networking::Sockets::MessageWebSocket m_socket;
    winrt::Windows::Storage::Streams::DataWriter m_writer{nullptr};
};
