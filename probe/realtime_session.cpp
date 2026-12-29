#include "realtime_session.h"

#include <windows.h>

#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Security.Cryptography.h>

#include <condition_variable>
#include <cstring>
#include <deque>
#include <mutex>

using namespace winrt;
using namespace Windows::Data::Json;
using namespace Windows::Foundation;
using namespace Windows::Networking::Sockets;
using namespace Windows::Security::Cryptography;
using namespace Windows::Storage::Streams;

namespace
{
    constexpr wchar_t kEndpoint[] = L"wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1";
    constexpr wchar_t kVoice[] = L"marin";
    constexpr wchar_t kEndCallTool[] = L"end_call";
    constexpr wchar_t kEndCallDescription[] =
        L"Ends the call. First ask whether the other person needs anything else and wait for the answer. Use this only "
        L"when they have nothing more or say goodbye, and never while a question is open. Say nothing in the "
        L"reply that uses it, not even that you are finishing: you will be asked for the goodbye right afterwards, and "
        L"then the line is closed.";
    constexpr wchar_t kGoodbyeRequest[] =
        L"The call is about to end. Thank the other person and say goodbye now, in one short sentence, in the "
        L"language of your session instructions.";
    constexpr wchar_t kApiKeyVariable[] = L"OPENAI_API_KEY";

    // US dollars per million tokens for gpt-realtime-2.1, from OpenAI's price page on 2026-12-25.
    constexpr double kTextInput = 4.0;
    constexpr double kAudioInput = 32.0;
    constexpr double kCachedInput = 0.4;
    constexpr double kTextOutput = 24.0;
    constexpr double kAudioOutput = 64.0;

    IJsonValue Text(std::wstring_view value) { return JsonValue::CreateStringValue(hstring{value}); }
    IJsonValue Number(double value) { return JsonValue::CreateNumberValue(value); }

    JsonObject Object(std::initializer_list<std::pair<wchar_t const*, IJsonValue>> members)
    {
        JsonObject object;
        for (auto const& [name, value] : members) object.SetNamedValue(name, value);
        return object;
    }

    // A missing or null member reads as an empty object, so lookups can be chained safely.
    JsonObject Child(JsonObject const& parent, wchar_t const* name)
    {
        if (parent.HasKey(name) && parent.GetNamedValue(name).ValueType() == JsonValueType::Object)
        {
            return parent.GetNamedObject(name);
        }
        return JsonObject{};
    }

    std::wstring StringOf(JsonObject const& parent, wchar_t const* name)
    {
        if (parent.HasKey(name) && parent.GetNamedValue(name).ValueType() == JsonValueType::String)
        {
            return std::wstring{parent.GetNamedString(name)};
        }
        return {};
    }

    double NumberOf(JsonObject const& parent, wchar_t const* name)
    {
        if (parent.HasKey(name) && parent.GetNamedValue(name).ValueType() == JsonValueType::Number)
        {
            return parent.GetNamedNumber(name);
        }
        return 0.0;
    }

    double EstimateCost(JsonObject const& usage)
    {
        auto const input = Child(usage, L"input_token_details");
        auto const cached = Child(input, L"cached_tokens_details");
        auto const output = Child(usage, L"output_token_details");
        double const cachedText = NumberOf(cached, L"text_tokens");
        double const cachedAudio = NumberOf(cached, L"audio_tokens");
        return ((NumberOf(input, L"text_tokens") - cachedText) * kTextInput +
                (NumberOf(input, L"audio_tokens") - cachedAudio) * kAudioInput + (cachedText + cachedAudio) * kCachedInput +
                NumberOf(output, L"text_tokens") * kTextOutput + NumberOf(output, L"audio_tokens") * kAudioOutput) /
               1'000'000.0;
    }

    // The id of the AI's request to end the call, or empty.
    std::wstring EndCallId(JsonObject const& response)
    {
        // An answer that was cut off does not count, even if it contained the request.
        if (StringOf(response, L"status") != L"completed" || !response.HasKey(L"output") ||
            response.GetNamedValue(L"output").ValueType() != JsonValueType::Array)
        {
            return {};
        }
        auto const output = response.GetNamedArray(L"output");
        for (uint32_t i = 0; i < output.Size(); ++i)
        {
            if (output.GetAt(i).ValueType() != JsonValueType::Object) continue;
            auto const item = output.GetObjectAt(i); // IJsonValue::GetObject collides with a windows.h macro
            if (StringOf(item, L"type") == L"function_call" && StringOf(item, L"name") == kEndCallTool) return StringOf(item, L"call_id");
        }
        return {};
    }

    std::vector<int16_t> DecodeSamples(std::wstring const& base64)
    {
        com_array<uint8_t> bytes;
        CryptographicBuffer::CopyToByteArray(CryptographicBuffer::DecodeFromBase64String(base64), bytes);
        std::vector<int16_t> samples(bytes.size() / sizeof(int16_t));
        if (!samples.empty()) std::memcpy(samples.data(), bytes.data(), samples.size() * sizeof(int16_t));
        return samples;
    }

    hstring Trim(std::wstring_view value)
    {
        constexpr wchar_t kBlank[] = L" \t\r\n\"";
        auto const first = value.find_first_not_of(kBlank);
        if (first == std::wstring_view::npos) return {};
        return hstring{value.substr(first, value.find_last_not_of(kBlank) - first + 1)};
    }
}

struct RealtimeSession::State
{
    std::mutex mutex;
    std::condition_variable changed;
    std::deque<RealtimeEvent> events;
    bool created = false;
    bool configured = false;
    bool closed = false;
    std::string failure; // first error before the session was ready

    void Push(RealtimeEvent event)
    {
        {
            std::scoped_lock lock(mutex);
            if (event.kind == RealtimeEvent::Kind::Closed)
            {
                if (closed) return;
                closed = true;
            }
            if (!configured && failure.empty() &&
                (event.kind == RealtimeEvent::Kind::Error || event.kind == RealtimeEvent::Kind::Closed))
            {
                failure = event.text;
            }
            events.push_back(std::move(event));
        }
        changed.notify_all();
    }

    void Mark(bool State::* flag)
    {
        {
            std::scoped_lock lock(mutex);
            this->*flag = true;
        }
        changed.notify_all();
    }

    void WaitFor(bool State::* flag, std::chrono::steady_clock::time_point deadline)
    {
        std::unique_lock lock(mutex);
        bool const finished = changed.wait_until(lock, deadline, [&] { return this->*flag || closed || !failure.empty(); });
        if (this->*flag) return;
        throw hresult_error(finished ? E_FAIL : HRESULT_FROM_WIN32(ERROR_TIMEOUT),
                            finished ? to_hstring(failure) : hstring{L"no answer from the Realtime API in time"});
    }

    void Handle(JsonObject const& message)
    {
        using Kind = RealtimeEvent::Kind;
        std::wstring const type = StringOf(message, L"type");
        if (type == L"response.output_audio.delta")
        {
            Push({.kind = Kind::Audio,
                  .itemId = to_string(StringOf(message, L"item_id")),
                  .contentIndex = static_cast<int>(NumberOf(message, L"content_index")),
                  .samples = DecodeSamples(StringOf(message, L"delta"))});
        }
        else if (type == L"input_audio_buffer.speech_started")
        {
            Push({.kind = Kind::CallerSpeechStarted});
        }
        else if (type == L"response.output_audio_transcript.done")
        {
            Push({.kind = Kind::Transcript, .text = to_string(StringOf(message, L"transcript"))});
        }
        else if (type == L"response.done")
        {
            auto const response = Child(message, L"response");
            std::string text = to_string(StringOf(response, L"status"));
            auto const problem = StringOf(Child(Child(response, L"status_details"), L"error"), L"message");
            if (!problem.empty()) text += ": " + to_string(problem);
            Push({.kind = Kind::ResponseDone, .text = text, .costUsd = EstimateCost(Child(response, L"usage"))});
            if (auto const callId = EndCallId(response); !callId.empty())
            {
                Push({.kind = Kind::EndCallRequested, .itemId = to_string(callId)});
            }
        }
        else if (type == L"error")
        {
            auto const error = Child(message, L"error");
            // The server's text for a wrong key repeats some of its characters, so it is not passed on.
            bool const wrongKey = StringOf(error, L"code") == L"invalid_api_key";
            Push({.kind = Kind::Error, .text = wrongKey ? "the API key was rejected" : to_string(StringOf(error, L"message"))});
        }
        else if (type == L"session.created")
        {
            Mark(&State::created);
        }
        else if (type == L"session.updated")
        {
            Mark(&State::configured);
        }
    }
};

std::optional<hstring> LoadOpenAiApiKey()
{
    wchar_t value[1024];
    DWORD const length = GetEnvironmentVariableW(kApiKeyVariable, value, static_cast<DWORD>(std::size(value)));
    if (length > 0 && length < std::size(value))
    {
        if (auto const key = Trim(value); !key.empty()) return key;
    }
    DWORD bytes = sizeof(value);
    if (RegGetValueW(HKEY_CURRENT_USER, L"Environment", kApiKeyVariable, RRF_RT_REG_SZ, nullptr, value, &bytes) == ERROR_SUCCESS)
    {
        if (auto const key = Trim(value); !key.empty()) return key;
    }
    return std::nullopt;
}

RealtimeSession::RealtimeSession(hstring const& apiKey, hstring const& instructions)
    : m_instructions(instructions), m_state(std::make_shared<State>())
{
    m_socket.Control().MessageType(SocketMessageType::Utf8);
    m_socket.Control().MaxMessageSize(16 * 1024 * 1024);
    m_socket.SetRequestHeader(L"Authorization", L"Bearer " + apiKey);

    m_socket.MessageReceived([state = m_state](MessageWebSocket const&, MessageWebSocketMessageReceivedEventArgs const& args)
    {
        try
        {
            auto const reader = args.GetDataReader(); // throws when the connection has failed
            reader.UnicodeEncoding(UnicodeEncoding::Utf8);
            state->Handle(JsonObject::Parse(reader.ReadString(reader.UnconsumedBufferLength())));
        }
        catch (hresult_error const& error)
        {
            state->Push({.kind = RealtimeEvent::Kind::Closed, .text = "connection failed: " + to_string(error.message())});
        }
    });
    m_socket.Closed([state = m_state](IWebSocket const&, WebSocketClosedEventArgs const& args)
    {
        state->Push({.kind = RealtimeEvent::Kind::Closed,
                     .text = "closed by the server, code " + std::to_string(args.Code()) + " " + to_string(args.Reason())});
    });
}

RealtimeSession::~RealtimeSession()
{
    try
    {
        m_socket.Close(1000, L"");
    }
    catch (hresult_error const&)
    {
        // Already closed or never opened.
    }
}

void RealtimeSession::Connect(std::chrono::seconds timeout)
{
    auto const deadline = std::chrono::steady_clock::now() + timeout;
    auto const connecting = m_socket.ConnectAsync(Uri{kEndpoint});
    if (connecting.wait_for(timeout) == AsyncStatus::Started)
    {
        connecting.Cancel();
        throw hresult_error(HRESULT_FROM_WIN32(ERROR_TIMEOUT), L"could not reach the Realtime API in time");
    }
    try
    {
        connecting.GetResults();
    }
    catch (hresult_error const& error)
    {
        // The handshake reports an HTTP status as 0x8019xxxx.
        if (error.code() == HTTP_E_STATUS_DENIED) throw hresult_error(error.code(), L"the API key was rejected (HTTP 401)");
        throw;
    }

    m_writer = DataWriter{m_socket.OutputStream()};
    m_state->WaitFor(&State::created, deadline);

    auto const format = [] { return Object({{L"type", Text(L"audio/pcm")}, {L"rate", Number(kRealtimeSampleRate)}}); };
    JsonArray tools;
    tools.Append(Object({
        {L"type", Text(L"function")},
        {L"name", Text(kEndCallTool)},
        {L"description", Text(kEndCallDescription)},
        {L"parameters", Object({{L"type", Text(L"object")}, {L"properties", JsonObject{}}})},
    }));
    Send(Object({
        {L"type", Text(L"session.update")},
        {L"session", Object({
            {L"type", Text(L"realtime")},
            {L"instructions", Text(m_instructions)},
            {L"tools", tools},
            {L"tool_choice", Text(L"auto")},
            {L"audio", Object({
                {L"input", Object({{L"format", format()}, {L"turn_detection", Object({{L"type", Text(L"semantic_vad")}})}})},
                {L"output", Object({{L"format", format()}, {L"voice", Text(kVoice)}})},
            })},
        })},
    }));
    m_state->WaitFor(&State::configured, deadline);
}

void RealtimeSession::SendAudio(std::span<int16_t const> samples)
{
    auto const bytes = reinterpret_cast<uint8_t const*>(samples.data());
    auto const buffer = CryptographicBuffer::CreateFromByteArray({bytes, static_cast<uint32_t>(samples.size_bytes())});
    Send(Object({{L"type", Text(L"input_audio_buffer.append")}, {L"audio", Text(CryptographicBuffer::EncodeToBase64String(buffer))}}));
}

void RealtimeSession::RequestResponse()
{
    Send(Object({{L"type", Text(L"response.create")}}));
}

void RealtimeSession::SayGoodbye(std::string_view callId)
{
    Send(Object({{L"type", Text(L"conversation.item.create")},
                 {L"item", Object({{L"type", Text(L"function_call_output")},
                                   {L"call_id", Text(to_hstring(callId))},
                                   {L"output", Text(kGoodbyeRequest)}})}}));
    Send(Object({{L"type", Text(L"response.create")}, {L"response", Object({{L"tool_choice", Text(L"none")}})}}));
}

void RealtimeSession::Truncate(std::string_view itemId, int contentIndex, uint64_t playedMs)
{
    Send(Object({{L"type", Text(L"conversation.item.truncate")},
                 {L"item_id", Text(to_hstring(itemId))},
                 {L"content_index", Number(contentIndex)},
                 {L"audio_end_ms", Number(static_cast<double>(playedMs))}}));
}

std::optional<RealtimeEvent> RealtimeSession::NextEvent()
{
    std::scoped_lock lock(m_state->mutex);
    if (m_state->events.empty()) return std::nullopt;
    RealtimeEvent event = std::move(m_state->events.front());
    m_state->events.pop_front();
    return event;
}

void RealtimeSession::Send(JsonObject const& message)
{
    m_writer.WriteString(message.Stringify());
    IAsyncOperation<uint32_t> const storing = m_writer.StoreAsync();
    if (storing.wait_for(std::chrono::seconds(10)) == AsyncStatus::Started)
    {
        storing.Cancel();
        throw hresult_error(HRESULT_FROM_WIN32(ERROR_TIMEOUT), L"sending to the Realtime API timed out");
    }
    storing.GetResults();
}
