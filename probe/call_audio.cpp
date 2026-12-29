#include "call_audio.h"

#include <windows.h>
#include <audioclient.h>
#include <audiopolicy.h>
#include <cfgmgr32.h>
#include <endpointvolume.h>
#include <mmdeviceapi.h>
#include <initguid.h>
#include <functiondiscoverykeys_devpkey.h>

#include <winrt/base.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>

using winrt::check_hresult;
using winrt::com_ptr;

namespace
{
    constexpr DWORD kSampleRate = 16000;
    constexpr REFERENCE_TIME kBufferDuration = 200 * 10000; // 200 ms in 100-ns units
    constexpr wchar_t kHandsFreeMarker[] = L"Hands-Free";

    com_ptr<IMMDeviceEnumerator> CreateEnumerator()
    {
        com_ptr<IMMDeviceEnumerator> enumerator;
        check_hresult(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(enumerator.put())));
        return enumerator;
    }

    std::wstring FriendlyName(IMMDevice* device)
    {
        com_ptr<IPropertyStore> properties;
        check_hresult(device->OpenPropertyStore(STGM_READ, properties.put()));
        PROPVARIANT value;
        PropVariantInit(&value);
        check_hresult(properties->GetValue(PKEY_Device_FriendlyName, &value));
        std::wstring name = value.vt == VT_LPWSTR ? value.pwszVal : L"";
        PropVariantClear(&value);
        return name;
    }

    // Device ids of all present audio endpoints. IMMDeviceEnumerator::EnumAudioEndpoints leaves out
    // the endpoints of a hands-free phone (seen on build 26200), yet they open normally by id.
    std::vector<std::wstring> PresentEndpointIds()
    {
        constexpr wchar_t kAudioEndpointClass[] = L"{c166523c-fe0c-4a94-a586-f1a80cfbbf3e}";
        constexpr std::wstring_view kInstancePrefix = L"SWD\\MMDEVAPI\\";
        constexpr ULONG kFilter = CM_GETIDLIST_FILTER_CLASS | CM_GETIDLIST_FILTER_PRESENT;

        ULONG length = 0;
        if (CM_Get_Device_ID_List_SizeW(&length, kAudioEndpointClass, kFilter) != CR_SUCCESS || length == 0)
        {
            return {};
        }
        std::vector<wchar_t> buffer(length);
        if (CM_Get_Device_ID_ListW(kAudioEndpointClass, buffer.data(), length, kFilter) != CR_SUCCESS)
        {
            return {};
        }

        std::vector<std::wstring> ids;
        for (wchar_t const* entry = buffer.data(); *entry != L'\0'; entry += wcslen(entry) + 1)
        {
            std::wstring_view const instance = entry;
            if (instance.starts_with(kInstancePrefix))
            {
                ids.emplace_back(instance.substr(kInstancePrefix.size()));
            }
        }
        return ids;
    }

    std::vector<com_ptr<IMMDevice>> FindEndpoints(EDataFlow flow, std::wstring_view phoneName)
    {
        auto const enumerator = CreateEnumerator();
        std::vector<com_ptr<IMMDevice>> matches;
        for (auto const& id : PresentEndpointIds())
        {
            com_ptr<IMMDevice> device;
            DWORD state = 0;
            // An endpoint may vanish between listing and opening; skip it.
            if (FAILED(enumerator->GetDevice(id.c_str(), device.put())) || FAILED(device->GetState(&state)) ||
                state != DEVICE_STATE_ACTIVE)
            {
                continue;
            }
            EDataFlow actualFlow = eAll;
            check_hresult(device.as<IMMEndpoint>()->GetDataFlow(&actualFlow));
            if (actualFlow != flow)
            {
                continue;
            }
            std::wstring const name = FriendlyName(device.get());
            if (name.find(phoneName) != std::wstring::npos && name.find(kHandsFreeMarker) != std::wstring::npos)
            {
                matches.push_back(device);
            }
        }
        return matches;
    }

    com_ptr<IAudioClient> InitializeClient(IMMDevice* device, DWORD extraFlags, DWORD sampleRate = kSampleRate)
    {
        com_ptr<IAudioClient> client;
        check_hresult(device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, client.put_void()));

        WAVEFORMATEX format{};
        format.wFormatTag = WAVE_FORMAT_PCM;
        format.nChannels = 1;
        format.nSamplesPerSec = sampleRate;
        format.wBitsPerSample = 16;
        format.nBlockAlign = 2;
        format.nAvgBytesPerSec = sampleRate * 2;
        // Let Windows convert between this format and whatever the call negotiated.
        check_hresult(client->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                         AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY | extraFlags,
                                         kBufferDuration, 0, &format, nullptr));
        return client;
    }

    com_ptr<IAudioClient> OpenClient(EDataFlow flow, std::wstring_view phoneName, DWORD sampleRate = kSampleRate)
    {
        auto const endpoints = FindEndpoints(flow, phoneName);
        if (endpoints.size() != 1)
        {
            throw winrt::hresult_error(HRESULT_FROM_WIN32(ERROR_NOT_FOUND),
                                       flow == eCapture ? L"expected exactly one call microphone" : L"expected exactly one call speaker");
        }
        return InitializeClient(endpoints.front().get(), 0, sampleRate);
    }

    std::string ProgramName(DWORD processId)
    {
        if (processId == 0) return "Windows system sounds";
        winrt::handle const process{OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, processId)};
        wchar_t path[MAX_PATH];
        DWORD length = MAX_PATH;
        if (!process || !QueryFullProcessImageNameW(process.get(), 0, path, &length))
        {
            return "process " + std::to_string(processId);
        }
        std::wstring_view const full{path, length};
        return winrt::to_string(full.substr(full.rfind(L'\\') + 1));
    }

    // Taps what the PC plays on its default call speaker, without touching the phone's endpoints.
    com_ptr<IAudioClient> OpenSpeakerLoopback()
    {
        com_ptr<IMMDevice> speaker;
        check_hresult(CreateEnumerator()->GetDefaultAudioEndpoint(eRender, eCommunications, speaker.put()));
        return InitializeClient(speaker.get(), AUDCLNT_STREAMFLAGS_LOOPBACK);
    }

    void Drain(IAudioCaptureClient* capture, SourceLevel& level)
    {
        UINT32 packet = 0;
        check_hresult(capture->GetNextPacketSize(&packet));
        while (packet > 0)
        {
            BYTE* data = nullptr;
            UINT32 frames = 0;
            DWORD flags = 0;
            check_hresult(capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr));
            ++level.packets;
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT)
            {
                ++level.silentPackets;
            }
            else
            {
                auto const samples = reinterpret_cast<int16_t const*>(data);
                for (UINT32 i = 0; i < frames; ++i)
                {
                    level.peak = std::max(level.peak, std::abs(samples[i] / 32768.0f));
                }
            }
            check_hresult(capture->ReleaseBuffer(frames));
            check_hresult(capture->GetNextPacketSize(&packet));
        }
    }

    void FillBeep(int16_t* samples, UINT32 frames, uint64_t& position)
    {
        constexpr double kStep = 2.0 * 3.14159265358979 * 440.0 / kSampleRate;
        for (UINT32 i = 0; i < frames; ++i, ++position)
        {
            bool const audible = position % (3ull * kSampleRate) < kSampleRate;
            samples[i] = audible ? static_cast<int16_t>(8000.0 * std::sin(kStep * static_cast<double>(position))) : int16_t{0};
        }
    }
}

std::vector<std::string> DescribeCallEndpoints(std::wstring_view phoneName)
{
    std::vector<std::string> lines;
    for (EDataFlow const flow : {eCapture, eRender})
    {
        for (auto const& device : FindEndpoints(flow, phoneName))
        {
            com_ptr<IAudioClient> client;
            check_hresult(device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, client.put_void()));
            WAVEFORMATEX* format = nullptr;
            check_hresult(client->GetMixFormat(&format));
            lines.push_back(winrt::to_string(FriendlyName(device.get())) + " | " + std::to_string(format->nSamplesPerSec) +
                            " Hz, " + std::to_string(format->nChannels) + " ch");
            CoTaskMemFree(format);
        }
    }
    return lines;
}

std::vector<std::string> DescribeDefaultCallDevices()
{
    std::vector<std::string> lines;
    for (EDataFlow const flow : {eCapture, eRender})
    {
        com_ptr<IMMDevice> device;
        bool const found = SUCCEEDED(CreateEnumerator()->GetDefaultAudioEndpoint(flow, eCommunications, device.put()));
        lines.push_back(std::string(flow == eCapture ? "microphone: " : "speaker: ") +
                        (found ? winrt::to_string(FriendlyName(device.get())) : "none"));
    }
    return lines;
}

com_ptr<IAudioClient> OpenCallMicrophone(std::wstring_view phoneName, DWORD sampleRate)
{
    return OpenClient(eCapture, phoneName, sampleRate);
}

com_ptr<IAudioClient> OpenCallSpeaker(std::wstring_view phoneName, DWORD sampleRate)
{
    return OpenClient(eRender, phoneName, sampleRate);
}

LocalVoiceDevices OpenLocalVoiceDevices(DWORD sampleRate)
{
    auto const enumerator = CreateEnumerator();
    com_ptr<IMMDevice> microphone;
    com_ptr<IMMDevice> speaker;
    check_hresult(enumerator->GetDefaultAudioEndpoint(eCapture, eCommunications, microphone.put()));
    check_hresult(enumerator->GetDefaultAudioEndpoint(eRender, eCommunications, speaker.put()));

    // Endpoint names look like "Headset Microphone (Device name)"; both ends share the last part.
    auto const deviceName = [](std::wstring const& name)
    {
        auto const open = name.find(L" (");
        return open == std::wstring::npos ? std::wstring{} : name.substr(open);
    };
    std::wstring const wanted = deviceName(FriendlyName(microphone.get()));
    LocalVoiceDevices devices;
    com_ptr<IMMDeviceCollection> speakers;
    check_hresult(enumerator->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, speakers.put()));
    UINT count = 0;
    check_hresult(speakers->GetCount(&count));
    for (UINT i = 0; i < count && !wanted.empty() && !devices.isHeadset; ++i)
    {
        com_ptr<IMMDevice> candidate;
        check_hresult(speakers->Item(i, candidate.put()));
        if (deviceName(FriendlyName(candidate.get())) == wanted)
        {
            speaker = candidate;
            devices.isHeadset = true;
        }
    }
    devices.microphone = InitializeClient(microphone.get(), 0, sampleRate);
    devices.speaker = InitializeClient(speaker.get(), 0, sampleRate);
    devices.description = winrt::to_string(FriendlyName(microphone.get()) + L" -> " + FriendlyName(speaker.get()));
    return devices;
}

std::vector<std::string> DescribeSpeakerPrograms()
{
    com_ptr<IMMDevice> speaker;
    check_hresult(CreateEnumerator()->GetDefaultAudioEndpoint(eRender, eCommunications, speaker.put()));
    com_ptr<IAudioSessionManager2> manager;
    check_hresult(speaker->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr, manager.put_void()));
    com_ptr<IAudioSessionEnumerator> sessions;
    check_hresult(manager->GetSessionEnumerator(sessions.put()));
    int count = 0;
    check_hresult(sessions->GetCount(&count));

    struct Program
    {
        DWORD processId;
        com_ptr<IAudioMeterInformation> meter;
        float peak;
    };
    std::vector<Program> programs;
    for (int i = 0; i < count; ++i)
    {
        com_ptr<IAudioSessionControl> session;
        check_hresult(sessions->GetSession(i, session.put()));
        DWORD processId = 0;
        session.as<IAudioSessionControl2>()->GetProcessId(&processId);
        programs.push_back({processId, session.as<IAudioMeterInformation>(), 0.0f});
    }
    for (int sample = 0; sample < 20; ++sample)
    {
        for (auto& program : programs)
        {
            float peak = 0.0f;
            if (SUCCEEDED(program.meter->GetPeakValue(&peak))) program.peak = std::max(program.peak, peak);
        }
        Sleep(50);
    }

    std::vector<std::string> lines;
    for (auto const& program : programs)
    {
        if (program.peak < 0.0005f) continue;
        char percent[16];
        std::snprintf(percent, sizeof(percent), "%.1f%%", program.peak * 100.0f);
        lines.push_back(ProgramName(program.processId) + " " + percent);
    }
    return lines;
}

void RunCallAudioTest(std::wstring_view phoneName, CallAudioOptions options, std::function<bool()> const& keepRunning,
                      std::function<void(CallLevels const&)> const& report)
{
    auto const loopbackClient = OpenSpeakerLoopback();
    com_ptr<IAudioCaptureClient> loopback;
    check_hresult(loopbackClient->GetService(IID_PPV_ARGS(loopback.put())));

    com_ptr<IAudioClient> microphoneClient;
    com_ptr<IAudioCaptureClient> microphone;
    if (options.openCallMicrophone)
    {
        microphoneClient = OpenClient(eCapture, phoneName);
        check_hresult(microphoneClient->GetService(IID_PPV_ARGS(microphone.put())));
    }

    com_ptr<IAudioClient> renderClient;
    com_ptr<IAudioRenderClient> render;
    UINT32 bufferFrames = 0;
    if (options.playBeeps)
    {
        renderClient = OpenClient(eRender, phoneName);
        check_hresult(renderClient->GetService(IID_PPV_ARGS(render.put())));
        check_hresult(renderClient->GetBufferSize(&bufferFrames));
        check_hresult(renderClient->Start());
    }
    check_hresult(loopbackClient->Start());
    if (microphoneClient) check_hresult(microphoneClient->Start());

    CallLevels levels;
    uint64_t position = 0;
    auto nextReport = std::chrono::steady_clock::now() + std::chrono::seconds(1);
    while (keepRunning())
    {
        Drain(loopback.get(), levels.pcSpeaker);
        if (microphone) Drain(microphone.get(), levels.callMicrophone);
        if (renderClient)
        {
            UINT32 padding = 0;
            check_hresult(renderClient->GetCurrentPadding(&padding));
            if (UINT32 const frames = bufferFrames - padding; frames > 0)
            {
                BYTE* data = nullptr;
                check_hresult(render->GetBuffer(frames, &data));
                FillBeep(reinterpret_cast<int16_t*>(data), frames, position);
                check_hresult(render->ReleaseBuffer(frames, 0));
            }
        }
        if (std::chrono::steady_clock::now() >= nextReport)
        {
            report(levels);
            levels = {};
            nextReport += std::chrono::seconds(1);
        }
        Sleep(10);
    }
    loopbackClient->Stop();
    if (microphoneClient) microphoneClient->Stop();
    if (renderClient) renderClient->Stop();
}
