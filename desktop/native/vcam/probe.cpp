// Diagnostic: what does the RawCam virtual camera actually expose to COM?
// Built by tools/build-vcam.ps1, run manually when a host app cannot see a pin.
#include <windows.h>
#include <dshow.h>
#include <stdio.h>

// {A7C4E5F1-9B32-4D6E-8F17-2C6D4B9E0A11}
static const GUID CLSID_RawCamVirtualCamera =
{ 0xa7c4e5f1, 0x9b32, 0x4d6e, { 0x8f, 0x17, 0x2c, 0x6d, 0x4b, 0x9e, 0x0a, 0x11 } };

static void PrintMediaType(const AM_MEDIA_TYPE* t)
{
    wprintf(L"    major=%08lX sub=%08lX format=%08lX sampleSize=%lu\n",
            t->majortype.Data1, t->subtype.Data1, t->formattype.Data1, t->lSampleSize);
    if (t->pbFormat && t->formattype == FORMAT_VideoInfo && t->cbFormat >= sizeof(VIDEOINFOHEADER))
    {
        const auto* v = reinterpret_cast<const VIDEOINFOHEADER*>(t->pbFormat);
        wprintf(L"      %ldx%ld bpp=%d compression=%c%c%c%c avgFrame=%lld\n",
                v->bmiHeader.biWidth, v->bmiHeader.biHeight, v->bmiHeader.biBitCount,
                (char)(v->bmiHeader.biCompression & 0xff),
                (char)((v->bmiHeader.biCompression >> 8) & 0xff),
                (char)((v->bmiHeader.biCompression >> 16) & 0xff),
                (char)((v->bmiHeader.biCompression >> 24) & 0xff),
                v->AvgTimePerFrame);
    }
}

static void FreeMediaType(AM_MEDIA_TYPE* t)
{
    if (t->pbFormat) CoTaskMemFree(t->pbFormat);
    if (t->pUnk) t->pUnk->Release();
    CoTaskMemFree(t);
}

int wmain()
{
    HRESULT hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    if (FAILED(hr)) { wprintf(L"CoInitializeEx failed %08lX\n", hr); return 1; }

    IBaseFilter* filter = nullptr;
    hr = CoCreateInstance(CLSID_RawCamVirtualCamera, nullptr, CLSCTX_INPROC_SERVER,
                          IID_IBaseFilter, reinterpret_cast<void**>(&filter));
    wprintf(L"CoCreateInstance hr=%08lX filter=%p\n", hr, static_cast<void*>(filter));
    if (FAILED(hr) || !filter) { CoUninitialize(); return 2; }

    IEnumPins* pins = nullptr;
    hr = filter->EnumPins(&pins);
    wprintf(L"EnumPins hr=%08lX\n", hr);
    if (FAILED(hr) || !pins) { filter->Release(); CoUninitialize(); return 3; }

    IPin* pin = nullptr;
    ULONG fetched = 0;
    int pinCount = 0;
    while (pins->Next(1, &pin, &fetched) == S_OK)
    {
        pinCount++;
        PIN_DIRECTION dir = PINDIR_INPUT;
        pin->QueryDirection(&dir);

        PIN_INFO info = {};
        pin->QueryPinInfo(&info);
        wprintf(L"pin #%d dir=%s name=%s\n", pinCount,
                dir == PINDIR_OUTPUT ? L"OUTPUT" : L"INPUT", info.achName);
        if (info.pFilter) info.pFilter->Release();

        IEnumMediaTypes* types = nullptr;
        if (SUCCEEDED(pin->EnumMediaTypes(&types)) && types)
        {
            AM_MEDIA_TYPE* type = nullptr;
            ULONG got = 0;
            while (types->Next(1, &type, &got) == S_OK)
            {
                PrintMediaType(type);
                FreeMediaType(type);
            }
            types->Release();
        }
        else
        {
            wprintf(L"    EnumMediaTypes FAILED hr=%08lX\n", hr);
        }

        // ffmpeg refuses a pin it cannot query for IAMStreamConfig.
        IAMStreamConfig* config = nullptr;
        hr = pin->QueryInterface(IID_IAMStreamConfig, reinterpret_cast<void**>(&config));
        wprintf(L"    QI(IAMStreamConfig) hr=%08lX ptr=%p\n", hr, static_cast<void*>(config));
        if (config)
        {
            int count = 0, size = 0;
            HRESULT chr = config->GetNumberOfCapabilities(&count, &size);
            wprintf(L"      GetNumberOfCapabilities hr=%08lX count=%d size=%d\n", chr, count, size);
            AM_MEDIA_TYPE* fmt = nullptr;
            HRESULT fhr = config->GetFormat(&fmt);
            wprintf(L"      GetFormat hr=%08lX\n", fhr);
            if (fmt) FreeMediaType(fmt);
            config->Release();
        }

        IPin* back = nullptr;
        hr = pin->QueryInterface(IID_IPin, reinterpret_cast<void**>(&back));
        wprintf(L"    QI(IPin) hr=%08lX\n", hr);
        if (back) back->Release();

        pin->Release();
        pin = nullptr;
    }
    pins->Release();

    if (pinCount == 0) wprintf(L"NO PINS on the filter\n");

    filter->Release();
    CoUninitialize();
    return pinCount > 0 ? 0 : 10;
}
