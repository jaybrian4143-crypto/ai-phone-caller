#include "voice_bridge.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <deque>
#include <string>
#include <vector>

using winrt::check_hresult;
using winrt::com_ptr;

namespace
{
    constexpr size_t kSendChunk = kRealtimeSampleRate / 25;  // 40 ms
    constexpr UINT32 kMaxQueued = kRealtimeSampleRate / 16; // keep about 60 ms in the device, so an interruption is quick

    // The AI sends speech faster than real time, so it is queued here and played piece by piece.
    class Playback
    {
    public:
        void Add(RealtimeEvent&& event)
        {
            if (event.itemId == m_discardedItem) return; // rest of an answer that was cut off
            m_queue.push_back({std::move(event.itemId), event.contentIndex, std::move(event.samples)});
        }

        void Fill(int16_t* output, UINT32 frames)
        {
            UINT32 filled = 0;
            while (filled < frames && !m_queue.empty())
            {
                auto& chunk = m_queue.front();
                if (chunk.itemId != m_item)
                {
                    m_item = chunk.itemId;
                    m_contentIndex = chunk.contentIndex;
                    m_written = 0;
                }
                auto const count = static_cast<UINT32>(std::min<size_t>(frames - filled, chunk.samples.size() - m_offset));
                std::copy_n(chunk.samples.data() + m_offset, count, output + filled);
                filled += count;
                m_offset += count;
                m_written += count;
                if (m_offset == chunk.samples.size())
                {
                    m_queue.pop_front();
                    m_offset = 0;
                }
            }
            std::fill(output + filled, output + frames, int16_t{0});
            m_silenceAfter = filled > 0 ? frames - filled : m_silenceAfter + frames;
        }

        bool IsFinished(UINT32 devicePadding) const { return m_queue.empty() && m_silenceAfter >= devicePadding; }

        // Drops everything not yet handed to the device. When an answer was still being heard, tells
        // the AI how far it got.
        void Interrupt(UINT32 devicePadding, RealtimeSession& session)
        {
            bool const audible = !m_queue.empty() || (!m_item.empty() && m_silenceAfter < devicePadding);
            if (!audible) return;

            uint64_t const unplayed = devicePadding > m_silenceAfter ? devicePadding - m_silenceAfter : 0;
            uint64_t played = m_written > unplayed ? m_written - unplayed : 0;
            if (!m_queue.empty() && m_queue.front().itemId != m_item)
            {
                // The next answer was waiting and none of it has been heard.
                m_item = m_queue.front().itemId;
                m_contentIndex = m_queue.front().contentIndex;
                played = 0;
            }
            m_queue.clear();
            m_offset = 0;
            session.Truncate(m_item, m_contentIndex, played * 1000 / kRealtimeSampleRate);
            m_discardedItem = m_item;
            m_item.clear();
        }

    private:
        struct Chunk
        {
            std::string itemId;
            int contentIndex;
            std::vector<int16_t> samples;
        };
        std::deque<Chunk> m_queue;
        size_t m_offset = 0; // into the front chunk
        std::string m_item;  // answer being played
        int m_contentIndex = 0;
        uint64_t m_written = 0;      // samples of that answer handed to the device
        uint64_t m_silenceAfter = 0; // silence handed to the device since the last speech
        std::string m_discardedItem;
    };

    void Collect(IAudioCaptureClient* capture, std::vector<int16_t>& samples)
    {
        UINT32 packet = 0;
        check_hresult(capture->GetNextPacketSize(&packet));
        while (packet > 0)
        {
            BYTE* data = nullptr;
            UINT32 frames = 0;
            DWORD flags = 0;
            check_hresult(capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr));
            auto const source = reinterpret_cast<int16_t const*>(data);
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT)
            {
                samples.insert(samples.end(), frames, int16_t{0});
            }
            else
            {
                samples.insert(samples.end(), source, source + frames);
            }
            check_hresult(capture->ReleaseBuffer(frames));
            check_hresult(capture->GetNextPacketSize(&packet));
        }
    }
}

BridgeEnd RunVoiceBridge(IAudioClient* captureClient, IAudioClient* renderClient, RealtimeSession& session,
                         std::function<bool()> const& keepRunning, BridgeLog const& log)
{
    com_ptr<IAudioCaptureClient> capture;
    com_ptr<IAudioRenderClient> render;
    check_hresult(captureClient->GetService(IID_PPV_ARGS(capture.put())));
    check_hresult(renderClient->GetService(IID_PPV_ARGS(render.put())));
    UINT32 bufferFrames = 0;
    check_hresult(renderClient->GetBufferSize(&bufferFrames));
    UINT32 const queueLimit = std::min(bufferFrames, kMaxQueued);

    check_hresult(renderClient->Start());
    check_hresult(captureClient->Start());
    session.RequestResponse();

    Playback playback;
    std::vector<int16_t> microphone;
    double totalCost = 0.0;
    BridgeEnd end = BridgeEnd::Stopped;
    bool endRequested = false;
    bool goodbyeSpoken = false;
    auto goodbyeDeadline = std::chrono::steady_clock::time_point::max();
    int finishedRounds = 0;
    while (end == BridgeEnd::Stopped && keepRunning())
    {
        UINT32 padding = 0;
        check_hresult(renderClient->GetCurrentPadding(&padding));

        while (auto event = session.NextEvent())
        {
            switch (event->kind)
            {
            case RealtimeEvent::Kind::Audio:
                playback.Add(std::move(*event));
                break;
            case RealtimeEvent::Kind::CallerSpeechStarted:
                if (endRequested) break; // the goodbye is played to its end
                log.write("other side", "started speaking");
                playback.Interrupt(padding, session);
                break;
            case RealtimeEvent::Kind::Transcript:
                log.write("AI said", event->text);
                break;
            case RealtimeEvent::Kind::ResponseDone:
            {
                totalCost += event->costUsd;
                char text[64];
                std::snprintf(text, sizeof(text), " | estimated total so far US$%.4f", totalCost);
                log.write("answer", event->text + text);
                if (endRequested) goodbyeSpoken = true;
                break;
            }
            case RealtimeEvent::Kind::EndCallRequested:
                log.write("AI", "wants to end the call");
                if (endRequested) break;
                endRequested = true;
                goodbyeDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
                session.SayGoodbye(event->itemId);
                break;
            case RealtimeEvent::Kind::Error:
                log.write("AI error", event->text);
                break;
            case RealtimeEvent::Kind::Closed:
                log.write("AI connection", event->text);
                end = BridgeEnd::ConnectionLost;
                break;
            }
        }
        if (end != BridgeEnd::Stopped) break;

        if (padding < queueLimit)
        {
            UINT32 const frames = queueLimit - padding;
            BYTE* data = nullptr;
            check_hresult(render->GetBuffer(frames, &data));
            playback.Fill(reinterpret_cast<int16_t*>(data), frames);
            check_hresult(render->ReleaseBuffer(frames, 0));
        }

        Collect(capture.get(), microphone);
        if (endRequested)
        {
            // Nothing more is sent, so no new answer starts. Hang up about a second after the last word.
            microphone.clear();
            if (std::chrono::steady_clock::now() >= goodbyeDeadline) goodbyeSpoken = true;
            finishedRounds = goodbyeSpoken && playback.IsFinished(padding) ? finishedRounds + 1 : 0;
            if (finishedRounds >= 60) end = BridgeEnd::EndedByAi;
        }
        else if (microphone.size() >= kSendChunk)
        {
            session.SendAudio(microphone);
            microphone.clear();
        }
        Sleep(10);
    }
    captureClient->Stop();
    renderClient->Stop();
    return end;
}
