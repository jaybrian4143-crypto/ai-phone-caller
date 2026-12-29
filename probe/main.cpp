// Probe: can this app act as the Bluetooth hands-free endpoint for a paired phone?
// Only the "dial" command places a call. Every step prints its raw result, because a denial has
// several distinct causes (no package identity, another app owning the phone, privacy setting).

#include "call_audio.h"
#include "realtime_session.h"
#include "voice_bridge.h"

#include <windows.h>
#include <appmodel.h>

#include <winrt/Windows.ApplicationModel.Calls.h>
#include <winrt/Windows.Devices.Enumeration.h>
#include <winrt/Windows.Devices.Radios.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.Metadata.h>
#include <winrt/Windows.Foundation.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <functional>
#include <iterator>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

using namespace winrt;
using namespace std::chrono_literals;
using namespace Windows::ApplicationModel::Calls;
using namespace Windows::Devices::Enumeration;
using namespace Windows::Devices::Radios;
using namespace Windows::Foundation;

namespace
{
    enum ExitCode : int
    {
        kOk = 0,
        kUsage = 1,
        kNoIdentity = 2,
        kRadioOff = 3,
        kNoPhone = 4,
        kAccessDenied = 5,
        kNotRegistered = 6,
        kConnectFailed = 7,
        kNoDialableLine = 8,
        kUnexpectedError = 9,
        kCallFailed = 10,
        kNoCallAudio = 11,
        kNoApiKey = 12,
        kNoPrompt = 13,
        kAiFailed = 14,
    };

    constexpr auto kAnswerTimeout = 45s;
    constexpr auto kPhaseLength = 10s;
    constexpr auto kLocalTalkLimit = 180s;
    constexpr auto kAiCallLimit = 180s; // after the answer

    // Set by Ctrl+C so that the call is still ended properly.
    std::atomic<bool> g_stopRequested{false};

    void Print(std::string_view step, std::string_view result)
    {
        std::printf("%-28.*s %.*s\n", static_cast<int>(step.size()), step.data(),
                    static_cast<int>(result.size()), result.data());
        std::fflush(stdout);
    }

    std::string Describe(hresult_error const& error)
    {
        char code[16];
        std::snprintf(code, sizeof(code), "0x%08X", static_cast<unsigned>(error.code().value));
        return std::string("ERROR ") + code + " " + to_string(error.message());
    }

    std::string Describe(SourceLevel const& level)
    {
        if (level.packets == 0) return "no data";
        char text[64];
        std::snprintf(text, sizeof(text), "%.1f%% (%u packets, %u silent)", level.peak * 100.0f, level.packets, level.silentPackets);
        return text;
    }

    std::string Describe(CallLevels const& levels)
    {
        return "PC speaker " + Describe(levels.pcSpeaker) + " | call mic " + Describe(levels.callMicrophone);
    }

    std::string_view ToText(bool value) { return value ? "true" : "false"; }

    std::string_view ToText(DeviceAccessStatus status)
    {
        switch (status)
        {
        case DeviceAccessStatus::Allowed: return "Allowed";
        case DeviceAccessStatus::DeniedByUser: return "DeniedByUser";
        case DeviceAccessStatus::DeniedBySystem: return "DeniedBySystem";
        default: return "Unspecified";
        }
    }

    std::string_view ToText(TransportDeviceAudioRoutingStatus status)
    {
        switch (status)
        {
        case TransportDeviceAudioRoutingStatus::CanRouteToLocalDevice: return "CanRouteToLocalDevice";
        case TransportDeviceAudioRoutingStatus::CannotRouteToLocalDevice: return "CannotRouteToLocalDevice";
        default: return "Unknown";
        }
    }

    std::string_view ToText(PhoneCallStatus status)
    {
        switch (status)
        {
        case PhoneCallStatus::Lost: return "Lost";
        case PhoneCallStatus::Incoming: return "Incoming";
        case PhoneCallStatus::Dialing: return "Dialing";
        case PhoneCallStatus::Talking: return "Talking";
        case PhoneCallStatus::Held: return "Held";
        case PhoneCallStatus::Ended: return "Ended";
        default: return "Unknown";
        }
    }

    std::string_view ToText(PhoneCallOperationStatus status)
    {
        switch (status)
        {
        case PhoneCallOperationStatus::Succeeded: return "Succeeded";
        case PhoneCallOperationStatus::TimedOut: return "TimedOut";
        case PhoneCallOperationStatus::ConnectionLost: return "ConnectionLost";
        case PhoneCallOperationStatus::InvalidCallState: return "InvalidCallState";
        default: return "OtherFailure";
        }
    }

    std::string_view ToText(PhoneCallAudioDevice device)
    {
        switch (device)
        {
        case PhoneCallAudioDevice::LocalDevice: return "this PC";
        case PhoneCallAudioDevice::RemoteDevice: return "the phone";
        default: return "Unknown";
        }
    }

    // Blocks for the result, but never longer than the timeout.
    template <typename Operation>
    auto GetWithin(Operation const& operation, TimeSpan timeout)
    {
        if (operation.wait_for(timeout) == AsyncStatus::Started)
        {
            operation.Cancel();
            throw hresult_error(HRESULT_FROM_WIN32(ERROR_TIMEOUT));
        }
        return operation.GetResults();
    }

    bool HasPackageIdentity()
    {
        UINT32 length = 0;
        return GetCurrentPackageFullName(&length, nullptr) != APPMODEL_ERROR_NO_PACKAGE;
    }

    bool IsBluetoothOn()
    {
        for (auto const& radio : GetWithin(Radio::GetRadiosAsync(), 15s))
        {
            if (radio.Kind() == RadioKind::Bluetooth)
            {
                return radio.State() == RadioState::On;
            }
        }
        return false;
    }

    std::vector<DeviceInformation> FindPhones(std::wstring_view nameFilter)
    {
        std::vector<DeviceInformation> phones;
        auto const found = GetWithin(
            DeviceInformation::FindAllAsync(PhoneLineTransportDevice::GetDeviceSelector()), 30s);
        for (auto const& device : found)
        {
            if (std::wstring_view(device.Name()).find(nameFilter) != std::wstring_view::npos)
            {
                phones.push_back(device);
            }
        }
        return phones;
    }

    // FromId can return null, which would otherwise crash without a log line.
    PhoneLineTransportDevice OpenTransport(DeviceInformation const& phone)
    {
        auto const transport = PhoneLineTransportDevice::FromId(phone.Id());
        if (!transport)
        {
            throw hresult_error(E_POINTER, L"PhoneLineTransportDevice.FromId returned null");
        }
        return transport;
    }

    // Registration may land shortly after RegisterApp returns.
    bool WaitUntilRegistered(PhoneLineTransportDevice const& transport)
    {
        for (int attempt = 0; attempt < 10; ++attempt)
        {
            if (transport.IsRegistered()) return true;
            Sleep(200);
        }
        return transport.IsRegistered();
    }

    // Returns the dialable line backed by this phone, or null when none appears in time.
    PhoneLine FindDialableLine(hstring const& transportId, std::chrono::seconds timeout)
    {
        std::mutex mutex;
        std::vector<guid> lineIds;

        auto const store = GetWithin(PhoneCallManager::RequestStoreAsync(), 15s);
        if (!store)
        {
            throw hresult_error(E_ACCESSDENIED, L"PhoneCallManager.RequestStoreAsync returned null");
        }
        auto const watcher = store.RequestLineWatcher();
        auto const onLine = [&](PhoneLineWatcher const&, PhoneLineWatcherEventArgs const& args)
        {
            std::scoped_lock lock(mutex);
            lineIds.push_back(args.LineId());
        };
        auto const added = watcher.LineAdded(auto_revoke, onLine);
        auto const updated = watcher.LineUpdated(auto_revoke, onLine);
        watcher.Start();

        PhoneLine dialable{nullptr};
        auto const deadline = std::chrono::steady_clock::now() + timeout;
        while (!dialable && std::chrono::steady_clock::now() < deadline)
        {
            std::vector<guid> pending;
            {
                std::scoped_lock lock(mutex);
                pending.swap(lineIds);
            }
            for (auto const& id : pending)
            {
                auto const line = GetWithin(PhoneLine::FromIdAsync(id), 10s);
                if (!line)
                {
                    continue;
                }
                bool const matches =
                    CompareStringOrdinal(line.TransportDeviceId().c_str(), -1, transportId.c_str(), -1, TRUE) == CSTR_EQUAL;
                Print("  line", to_string(line.DisplayName()) + " | this phone=" + std::string(ToText(matches)) +
                                    " | CanDial=" + std::string(ToText(line.CanDial())));
                if (matches && line.CanDial())
                {
                    dialable = line;
                }
            }
            Sleep(200);
        }
        watcher.Stop();
        return dialable;
    }

    // Read-only: reports the current state and changes nothing.
    int Status()
    {
        bool const identity = HasPackageIdentity();
        Print("package identity", ToText(identity));
        Print("call control API (v6)", ToText(Metadata::ApiInformation::IsApiContractPresent(
                                           L"Windows.ApplicationModel.Calls.CallsPhoneContract", 6)));
        bool const radioOn = IsBluetoothOn();
        Print("Bluetooth on", ToText(radioOn));

        auto const phones = FindPhones(L"");
        Print("hands-free phones found", std::to_string(phones.size()));
        for (auto const& phone : phones)
        {
            std::string detail = to_string(phone.Name());
            try
            {
                auto const transport = OpenTransport(phone);
                detail += " | audio=" + std::string(ToText(transport.AudioRoutingStatus()));
                detail += " | registered to this app=" + std::string(ToText(transport.IsRegistered()));
            }
            catch (hresult_error const& error)
            {
                detail += " | " + Describe(error);
            }
            Print("  phone", detail);
            for (auto const& endpoint : DescribeCallEndpoints(phone.Name()))
            {
                Print("  call audio", endpoint);
            }
        }

        for (auto const& device : DescribeDefaultCallDevices())
        {
            Print("PC default for calls", device);
        }

        if (!identity) return kNoIdentity;
        if (!radioOn) return kRadioOff;
        return phones.empty() ? kNoPhone : kOk;
    }

    // Resolves the name filter to exactly one phone, so a registration never hits the wrong device.
    DeviceInformation SelectPhone(std::wstring_view nameFilter)
    {
        auto const phones = FindPhones(nameFilter);
        Print("matching phones", std::to_string(phones.size()));
        return phones.size() == 1 ? phones.front() : nullptr;
    }

    int Register(std::wstring_view nameFilter)
    {
        Print("package identity", ToText(HasPackageIdentity()));
        if (!HasPackageIdentity()) return kNoIdentity;

        bool const radioOn = IsBluetoothOn();
        Print("Bluetooth on", ToText(radioOn));
        if (!radioOn) return kRadioOff;

        auto const phone = SelectPhone(nameFilter);
        if (!phone) return kNoPhone;

        auto const transport = OpenTransport(phone);
        auto const access = GetWithin(transport.RequestAccessAsync(), 120s);
        Print("RequestAccessAsync", ToText(access));
        if (access != DeviceAccessStatus::Allowed) return kAccessDenied;

        Print("IsRegistered (before)", ToText(transport.IsRegistered()));
        if (!transport.IsRegistered())
        {
            try
            {
                transport.RegisterApp();
                Print("RegisterApp", "returned without error");
            }
            catch (hresult_error const& error)
            {
                Print("RegisterApp", Describe(error));
            }
        }
        // RegisterApp can fail silently, so only this check counts.
        bool const registered = WaitUntilRegistered(transport);
        Print("IsRegistered (after)", ToText(registered));
        if (!registered) return kNotRegistered;

        bool const connected = GetWithin(transport.ConnectAsync(), 60s);
        Print("ConnectAsync", ToText(connected));
        Print("audio routing", ToText(transport.AudioRoutingStatus()));
        if (!connected) return kConnectFailed;

        bool const dialable = FindDialableLine(phone.Id(), 20s) != nullptr;
        Print("dialable line", ToText(dialable));
        return dialable ? kOk : kNoDialableLine;
    }

    // Connects to an already registered phone and returns its line, or null after logging why not.
    PhoneLine OpenLine(std::wstring_view nameFilter)
    {
        auto const phone = SelectPhone(nameFilter);
        if (!phone) return nullptr;
        auto const transport = OpenTransport(phone);
        if (GetWithin(transport.RequestAccessAsync(), 120s) != DeviceAccessStatus::Allowed ||
            !GetWithin(transport.ConnectAsync(), 60s))
        {
            Print("connect", "failed");
            return nullptr;
        }
        return FindDialableLine(phone.Id(), 20s);
    }

    // Lists the calls Windows sees on this phone. With endNumber, also hangs up the live calls to
    // exactly that number and leaves every other call alone.
    int Calls(std::wstring_view nameFilter, std::wstring_view endNumber = {})
    {
        auto const line = OpenLine(nameFilter);
        if (!line) return kNoDialableLine;

        auto const calls = GetWithin(line.GetAllActivePhoneCallsAsync(), 15s).AllActivePhoneCalls();
        Print("calls listed", std::to_string(calls.Size()));
        for (auto const& call : calls)
        {
            auto const info = call.GetPhoneCallInfo();
            auto const owned = info.PhoneNumber(); // the view below needs it
            std::wstring_view const number = owned;
            auto const direction = info.CallDirection();
            auto const age = std::chrono::duration_cast<std::chrono::seconds>(clock::now() - info.StartTime()).count();
            auto const status = call.Status();
            Print("  call", std::string(ToText(status)) + " | " +
                                (direction == PhoneCallDirection::Outgoing ? "outgoing" : direction == PhoneCallDirection::Incoming ? "incoming" : "direction unknown") +
                                " | started " + std::to_string(age) + " s ago | number ends in " +
                                to_string(number.substr(number.size() > 3 ? number.size() - 3 : 0)) +
                                " | sound is on " + std::string(ToText(call.AudioDevice())));
            if (!endNumber.empty() && number == endNumber && status != PhoneCallStatus::Ended && status != PhoneCallStatus::Lost)
            {
                Print("  hang up", ToText(GetWithin(call.EndAsync(), 10s)));
            }
        }
        return kOk;
    }

    // Accepts full phone numbers only, which also keeps emergency and service short codes out.
    bool IsFullPhoneNumber(std::wstring_view number)
    {
        if (number.starts_with(L'+')) number.remove_prefix(1);
        return number.size() >= 8 && number.size() <= 15 &&
               std::all_of(number.begin(), number.end(), [](wchar_t c) { return c >= L'0' && c <= L'9'; });
    }

    bool IsOver(PhoneCall const& call)
    {
        auto const status = call.Status();
        return status == PhoneCallStatus::Ended || status == PhoneCallStatus::Lost;
    }

    // First call on the line that is still going on, or null. Windows keeps listing finished calls.
    PhoneCall FindLiveCall(PhoneLine const& line)
    {
        for (auto const& call : GetWithin(line.GetAllActivePhoneCallsAsync(), 15s).AllActivePhoneCalls())
        {
            if (!IsOver(call)) return call;
        }
        return nullptr;
    }

    // A call object can report "Ended" while the phone is still calling: Windows may replace the
    // object, and for some seconds the line lists no live call at all. So the call only counts as
    // over when the line stays clear for the whole grace period. Otherwise "call" is switched to
    // the replacement.
    bool IsCallOver(PhoneCall& call, PhoneLine const& line)
    {
        constexpr auto kGrace = 15s; // the gap seen so far was at most about 7 s
        if (!IsOver(call)) return false;
        auto const deadline = std::chrono::steady_clock::now() + kGrace;
        do
        {
            if (auto const live = FindLiveCall(line))
            {
                Print("call object replaced", ToText(live.Status()));
                call = live;
                return false;
            }
            Sleep(250);
        } while (std::chrono::steady_clock::now() < deadline);
        return true;
    }

    // Follows a call that this program placed: logs its state and keeps its sound on the PC.
    class CallMonitor
    {
    public:
        using Clock = std::chrono::steady_clock;

        // "call" is switched when Windows replaces the call object, so it is kept by reference.
        CallMonitor(PhoneCall& call, PhoneLine const& line) : m_call(call), m_line(line) {}

        std::string Label(char const* what) const
        {
            char text[32];
            std::snprintf(text, sizeof(text), "  %s at %.1f s", what, std::chrono::duration<double>(Clock::now() - m_started).count());
            return text;
        }

        // Logs every change, and asks again when the sound leaves the PC: it can fall back to the phone.
        bool IsAlive()
        {
            auto const now = Clock::now();
            if (now >= m_nextCheck)
            {
                m_nextCheck = now + 250ms;
                auto const device = m_call.AudioDevice();
                std::string const state = std::string(ToText(m_call.Status())) + " | sound is on " + std::string(ToText(device));
                if (state != m_lastState)
                {
                    Print(Label("state"), state);
                    m_lastState = state;
                }
                if (device != PhoneCallAudioDevice::LocalDevice && now >= m_nextRouteRequest && m_routeRequests < 8 && !IsOver(m_call))
                {
                    ++m_routeRequests;
                    m_nextRouteRequest = now + 3s;
                    Print(Label("request"), "move sound to this PC");
                    m_call.ChangeAudioDeviceAsync(PhoneCallAudioDevice::LocalDevice); // the state log shows the outcome
                }
            }
            return !g_stopRequested && !IsCallOver(m_call, m_line);
        }

        bool WaitForAnswer()
        {
            while (m_call.Status() != PhoneCallStatus::Talking)
            {
                if (!IsAlive() || Clock::now() - m_started >= kAnswerTimeout)
                {
                    Print(Label("no answer"), ToText(m_call.Status()));
                    return false;
                }
                Sleep(50);
            }
            return true;
        }

    private:
        PhoneCall& m_call;
        PhoneLine m_line;
        Clock::time_point m_started = Clock::now();
        Clock::time_point m_nextCheck = m_started;
        Clock::time_point m_nextRouteRequest = m_started;
        int m_routeRequests = 0;
        std::string m_lastState;
    };

    // Runs the audio test and returns when it is done or the call ends; Dial hangs up.
    // After the answer, three phases of equal length change one thing at a time. The PC speaker,
    // where Windows itself plays the other party, is measured in all of them:
    //   1 control: opens none of the phone's audio endpoints
    //   2 also opens the call microphone
    //   3 also plays beeps into the call
    int TestCall(PhoneCall& call, PhoneLine const& line, hstring const& phoneName)
    {
        using Clock = CallMonitor::Clock;
        CallMonitor monitor{call, line};
        if (!monitor.WaitForAnswer()) return kCallFailed;
        auto const label = [&](char const* what) { return monitor.Label(what); };
        auto const isAlive = [&] { return monitor.IsAlive(); };
        auto const answered = Clock::now();
        auto const inPhase = [&](int phase) { return isAlive() && Clock::now() - answered < phase * kPhaseLength; };
        auto const report = [&](CallLevels const& levels)
        {
            Print(label("level"), Describe(levels) + " | sound is on " + std::string(ToText(call.AudioDevice())));
        };

        bool audioRan = true;
        for (int phase = 1; phase <= 3; ++phase)
        {
            CallAudioOptions const options{.openCallMicrophone = phase >= 2, .playBeeps = phase == 3};
            Print(label("PHASE"), phase == 1 ? "1: PC speaker only" : phase == 2 ? "2: + call microphone" : "3: + beeps");
            try
            {
                if (phase == 1)
                {
                    // The last program list of the control phase, when the other party is speaking.
                    RunCallAudioTest(phoneName, options, [&] { return inPhase(1) && Clock::now() - answered < kPhaseLength - 2s; }, report);
                    for (auto const& program : DescribeSpeakerPrograms()) Print(label("heard from"), program);
                }
                RunCallAudioTest(phoneName, options, [&] { return inPhase(phase); }, report);
            }
            catch (hresult_error const& error)
            {
                Print("call audio", Describe(error));
                audioRan = false;
                while (inPhase(phase)) Sleep(50); // keep the phase timing
            }
        }
        return audioRan ? kOk : kNoCallAudio;
    }

    // Lets the AI talk to the other party until one side ends the call or the time limit; Dial hangs up.
    int AiCall(PhoneCall& call, PhoneLine const& line, hstring const& phoneName, RealtimeSession& session)
    {
        CallMonitor monitor{call, line};
        // The ring tone also arrives on the call microphone, so the AI only listens after the answer.
        if (!monitor.WaitForAnswer()) return kCallFailed;

        auto const microphone = OpenCallMicrophone(phoneName, kRealtimeSampleRate);
        auto const speaker = OpenCallSpeaker(phoneName, kRealtimeSampleRate);
        auto const deadline = CallMonitor::Clock::now() + kAiCallLimit;
        auto const end = RunVoiceBridge(
            microphone.get(), speaker.get(), session,
            [&] { return CallMonitor::Clock::now() < deadline && monitor.IsAlive(); }, {Print});
        Print(monitor.Label("finished"), end == BridgeEnd::EndedByAi        ? "the AI ended the call"
                                         : end == BridgeEnd::ConnectionLost ? "the AI connection was lost"
                                                                            : "the other party hung up, stopped, or time limit reached");
        return end == BridgeEnd::ConnectionLost ? kAiFailed : kOk;
    }

    // Returns true only when the call is confirmed over. Never throws, so it always gets its chance.
    bool EndCall(PhoneCall& call, PhoneLine const& line) noexcept
    {
        if (!call) return false;
        for (int attempt = 0; attempt < 4; ++attempt)
        {
            try
            {
                if (IsCallOver(call, line))
                {
                    Print("call state", "over: the line stayed clear");
                    return true;
                }
                Print("hang up", ToText(GetWithin(call.EndAsync(), 10s)));
            }
            catch (hresult_error const& error)
            {
                Print("hang up", Describe(error));
            }
            catch (...)
            {
                Print("hang up", "unexpected exception");
            }
            Sleep(1000);
        }
        return false;
    }

    // What to do with a call once it has been placed; the exit code is passed on.
    using CallBody = std::function<int(PhoneCall&, PhoneLine const&, hstring const& phoneName)>;

    // Places a call, runs the body and always hangs up afterwards.
    int Dial(std::wstring_view nameFilter, std::wstring_view number, CallBody const& body)
    {
        if (!IsFullPhoneNumber(number))
        {
            Print("number refused", "use a full phone number: 8 to 15 digits, optional leading +");
            return kUsage;
        }

        auto const phone = SelectPhone(nameFilter);
        if (!phone) return kNoPhone;
        auto const transport = OpenTransport(phone);
        if (!transport.IsRegistered())
        {
            Print("registered to this app", "false (run register first)");
            return kNotRegistered;
        }
        // Access is granted per process: without this, ConnectAsync fails with E_ACCESSDENIED.
        auto const access = GetWithin(transport.RequestAccessAsync(), 120s);
        Print("RequestAccessAsync", ToText(access));
        if (access != DeviceAccessStatus::Allowed) return kAccessDenied;
        bool const connected = GetWithin(transport.ConnectAsync(), 60s);
        Print("ConnectAsync", ToText(connected));
        if (!connected) return kConnectFailed;

        auto const line = FindDialableLine(phone.Id(), 20s);
        if (!line) return kNoDialableLine;

        // With no live call beforehand, any live call found after dialing is ours to end.
        if (FindLiveCall(line))
        {
            Print("dial", "refused: the phone is already in a call");
            return kCallFailed;
        }

        SetConsoleCtrlHandler([](DWORD) -> BOOL { g_stopRequested = true; return TRUE; }, TRUE);
        hstring const target{number};
        PhoneCall call{nullptr};
        try
        {
            auto const result = GetWithin(line.DialWithResultAsync(target, target), 30s);
            Print("dial", ToText(result.DialCallStatus()));
            call = result.DialedCall();
        }
        catch (hresult_error const& error)
        {
            Print("dial", Describe(error));
        }
        int exitCode = kUnexpectedError;
        try
        {
            // The phone may be calling even when no call object came back.
            for (int attempt = 0; !call && attempt < 10; ++attempt)
            {
                Sleep(500);
                call = FindLiveCall(line);
            }
            if (call) exitCode = body(call, line, phone.Name());
        }
        catch (hresult_error const& error)
        {
            Print("call failure", Describe(error));
        }
        catch (...)
        {
            Print("call failure", "unexpected exception");
        }

        if (!EndCall(call, line))
        {
            Print("WARNING", "the call may still be active: hang up on the phone");
            return kCallFailed;
        }
        return exitCode;
    }

    // Measures the PC speaker for a few seconds without any call, to check that the tap works.
    int Speaker()
    {
        auto const deadline = std::chrono::steady_clock::now() + 5s;
        RunCallAudioTest({}, {}, [&] { return std::chrono::steady_clock::now() < deadline; },
                         [](CallLevels const& levels) { Print("PC speaker", Describe(levels.pcSpeaker)); });
        for (auto const& program : DescribeSpeakerPrograms()) Print("heard from", program);
        return kOk;
    }

    // UTF-8 text file with the instructions for the AI; empty when it cannot be read.
    hstring ReadPrompt(std::wstring_view path)
    {
        std::ifstream file{std::filesystem::path{path}, std::ios::binary};
        std::string text{std::istreambuf_iterator<char>{file}, std::istreambuf_iterator<char>{}};
        if (text.starts_with("\xEF\xBB\xBF")) text.erase(0, 3);
        return to_hstring(text);
    }

    std::optional<hstring> RequireApiKey()
    {
        auto const key = LoadOpenAiApiKey();
        Print("OpenAI API key", key ? "set" : "not set (environment variable OPENAI_API_KEY)");
        return key;
    }

    // Connects and applies the settings, then disconnects. Sends no audio and asks for no answer.
    int AiCheck()
    {
        auto const key = RequireApiKey();
        if (!key) return kNoApiKey;
        RealtimeSession session{*key, L"Connection check."};
        session.Connect(20s);
        Print("AI connection", "ready");
        return kOk;
    }

    // Talks to the AI through the PC's own headset, without any phone.
    int AiLocal(std::wstring_view promptPath)
    {
        auto const prompt = ReadPrompt(promptPath);
        if (prompt.empty())
        {
            Print("prompt", "file is missing or empty");
            return kNoPrompt;
        }
        auto const key = RequireApiKey();
        if (!key) return kNoApiKey;

        auto const devices = OpenLocalVoiceDevices(kRealtimeSampleRate);
        Print("talking through", devices.description);
        if (!devices.isHeadset) Print("WARNING", "microphone and speaker differ: the AI may hear itself");

        RealtimeSession session{*key, prompt};
        session.Connect(20s);
        Print("AI connection", "ready, press Ctrl+C to stop");

        SetConsoleCtrlHandler([](DWORD) -> BOOL { g_stopRequested = true; return TRUE; }, TRUE);
        auto const deadline = std::chrono::steady_clock::now() + kLocalTalkLimit;
        auto const end = RunVoiceBridge(
            devices.microphone.get(), devices.speaker.get(), session,
            [&] { return !g_stopRequested && std::chrono::steady_clock::now() < deadline; }, {Print});
        Print("finished", end == BridgeEnd::EndedByAi        ? "the AI ended the conversation"
                          : end == BridgeEnd::ConnectionLost ? "the AI connection was lost"
                                                             : "stopped or time limit reached");
        return end == BridgeEnd::ConnectionLost ? kAiFailed : kOk;
    }

    // Places a real call on which the AI speaks.
    int AiDial(std::wstring_view nameFilter, std::wstring_view number, std::wstring_view promptPath)
    {
        auto const prompt = ReadPrompt(promptPath);
        if (prompt.empty())
        {
            Print("prompt", "file is missing or empty");
            return kNoPrompt;
        }
        auto const key = RequireApiKey();
        if (!key) return kNoApiKey;

        // Connect first: a problem with the AI must not cost a phone call.
        RealtimeSession session{*key, prompt};
        session.Connect(20s);
        Print("AI connection", "ready");
        return Dial(nameFilter, number, [&](PhoneCall& call, PhoneLine const& line, hstring const& phoneName)
        {
            return AiCall(call, line, phoneName, session);
        });
    }

    int Unregister(std::wstring_view nameFilter)
    {
        auto const phone = SelectPhone(nameFilter);
        if (!phone) return kNoPhone;

        auto const transport = OpenTransport(phone);
        // Access is granted per process, for unregistering as well.
        auto const access = GetWithin(transport.RequestAccessAsync(), 120s);
        Print("RequestAccessAsync", ToText(access));
        if (access != DeviceAccessStatus::Allowed) return kAccessDenied;
        transport.UnregisterApp();
        bool const registered = transport.IsRegistered();
        Print("IsRegistered (after)", ToText(registered));
        return registered ? kUnexpectedError : kOk;
    }
}

int wmain(int argc, wchar_t** argv)
{
    SetConsoleOutputCP(CP_UTF8);
    init_apartment();

    std::wstring_view const command = argc > 1 ? argv[1] : L"";
    try
    {
        if (command == L"status" && argc == 2) return Status();
        if (command == L"speaker" && argc == 2) return Speaker();
        if (command == L"register" && argc == 3) return Register(argv[2]);
        if (command == L"unregister" && argc == 3) return Unregister(argv[2]);
        if (command == L"calls" && argc == 3) return Calls(argv[2]);
        if (command == L"hangup" && argc == 4) return Calls(argv[2], argv[3]);
        // Superseded by the app on the phone. When a call object disappears, this probe takes the next live
        // call for the same one, which could be a call of the user. So it no longer dials by itself.
        bool const mayDial = GetEnvironmentVariableW(L"PHONE_PROBE_MAY_DIAL", nullptr, 0) > 0;
        if (!mayDial && (command == L"dial" || command == L"ai-dial" || command == L"hangup"))
        {
            Print("dial", "refused: superseded by the app, see README.md");
            return 1;
        }
        if (command == L"dial" && argc == 4) return Dial(argv[2], argv[3], TestCall);
        if (command == L"ai-check" && argc == 2) return AiCheck();
        if (command == L"ai-local" && argc == 3) return AiLocal(argv[2]);
        if (command == L"ai-dial" && argc == 5) return AiDial(argv[2], argv[3], argv[4]);
    }
    catch (hresult_error const& error)
    {
        Print("unexpected failure", Describe(error));
        return kUnexpectedError;
    }

    std::puts("usage: phone-probe status\n"
              "       phone-probe speaker\n"
              "       phone-probe register <part of phone name>\n"
              "       phone-probe unregister <part of phone name>\n"
              "       phone-probe calls <part of phone name>\n"
              "       phone-probe hangup <part of phone name> <full number>\n"
              "       phone-probe dial <part of phone name> <full number>   (places a real call)\n"
              "       phone-probe ai-check                    (connects to the AI, sends no audio)\n"
              "       phone-probe ai-local <prompt file>      (talk to the AI on this PC, billed by OpenAI)\n"
              "       phone-probe ai-dial <part of phone name> <full number> <prompt file>\n"
              "                                               (places a real call on which the AI speaks)");
    return kUsage;
}
