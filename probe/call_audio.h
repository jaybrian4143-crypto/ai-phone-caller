#pragma once

#include <windows.h>
#include <audioclient.h>
#include <winrt/base.h>

#include <functional>
#include <string>
#include <string_view>
#include <vector>

// Windows exposes a connected hands-free phone as a microphone (the other party's voice) and a
// speaker (what the other party hears). These helpers use those two endpoints directly.

// One line per matching endpoint, with its native format. Opens no audio stream.
std::vector<std::string> DescribeCallEndpoints(std::wstring_view phoneName);

// What arrived from one source during about one second. The counters tell "no data at all"
// (packets == 0) from "Windows marks it silent" (silentPackets) and "really quiet" (low peak).
struct SourceLevel
{
    float peak = 0.0f; // 0..1
    unsigned packets = 0;
    unsigned silentPackets = 0;
};

struct CallLevels
{
    SourceLevel pcSpeaker; // everything the PC plays on its default call speaker, tapped as loopback
    SourceLevel callMicrophone; // the phone's own hands-free microphone endpoint
};

struct CallAudioOptions
{
    bool openCallMicrophone = false;
    bool playBeeps = false; // a one-second beep every three seconds into the call speaker
};

// Names of the default microphone and speaker for calls, which Windows itself uses for a call.
std::vector<std::string> DescribeDefaultCallDevices();

// The PC's own microphone and speaker, for trying the AI without a call. Prefers the speaker of the
// same headset as the microphone: with a separate loudspeaker the AI would hear itself.
struct LocalVoiceDevices
{
    winrt::com_ptr<IAudioClient> microphone;
    winrt::com_ptr<IAudioClient> speaker;
    std::string description;
    bool isHeadset = false;
};
LocalVoiceDevices OpenLocalVoiceDevices(DWORD sampleRate);

// The phone's own endpoints: what the other party says, and what they hear.
winrt::com_ptr<IAudioClient> OpenCallMicrophone(std::wstring_view phoneName, DWORD sampleRate);
winrt::com_ptr<IAudioClient> OpenCallSpeaker(std::wstring_view phoneName, DWORD sampleRate);

// Listens to the PC's default call speaker for one second and names every program heard on it.
std::vector<std::string> DescribeSpeakerPrograms();

// While keepRunning() is true, measures the PC speaker (always) and the call microphone (optional)
// and reports about once per second. Endpoints that are not requested are not opened. Nothing is
// recorded. Throws winrt::hresult_error on unusable endpoints.
void RunCallAudioTest(std::wstring_view phoneName, CallAudioOptions options, std::function<bool()> const& keepRunning,
                      std::function<void(CallLevels const&)> const& report);
