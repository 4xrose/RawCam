//------------------------------------------------------------------------------
// RawCam Virtual Camera
//
// A DirectShow source filter that publishes frames written by the RawCam desktop
// app through a shared-memory block, so any application that can open a webcam
// (OBS, Zoom, Discord, Chrome, ffmpeg) can use a phone as its camera.
//
// Design notes
//  * BGRA on the wire, YUY2 at the pin: YUY2 is the one uncompressed format
//    every capture consumer accepts, and converting here means the feeder writes
//    exactly what it already decoded.
//  * The filter scales and letterboxes rather than refusing a format, because
//    apps routinely ask for 640x480 while the phone streams 1280x720.
//  * When RawCam is not running the filter still delivers frames — a black
//    "no signal" picture — so consumers never see the stream stall.
//------------------------------------------------------------------------------

#include <streams.h>
#include <dvdmedia.h>
#include <vfwmsgs.h>

#include <cstring>
#include <new>
#include <stdio.h>
#include <wchar.h>

// IKsPropertySet is already declared by the DirectShow headers pulled in above
// (ksproxy.h itself cannot be included here: it needs PKSMETHOD/PKSEVENT from
// ks.h, which collide with the base-class headers). Only the support flag may be
// missing, and the SDK's value is the one the property contract defines.
#ifndef KSPROPERTY_SUPPORT_GET
#define KSPROPERTY_SUPPORT_GET (0x00000001)
#endif

#ifndef VFW_S_NO_MORE_TYPES
#define VFW_S_NO_MORE_TYPES ((HRESULT)0x00040103L)
#endif

// {A7C4E5F1-9B32-4D6E-8F17-2C6D4B9E0A11}
static const GUID CLSID_RawCamVirtualCamera =
{ 0xa7c4e5f1, 0x9b32, 0x4d6e, { 0x8f, 0x17, 0x2c, 0x6d, 0x4b, 0x9e, 0x0a, 0x11 } };

static const LONGLONG kUnitsPerSecond = 10000000;   // DirectShow hundred-ns ticks
static const DWORD    kMagic   = 0x43564352;        // 'RCVC'
static const DWORD    kVersion = 1;
static const wchar_t  kMappingName[] = L"Local\\RawCam.VirtualCamera.v1";
static const wchar_t  kMutexName[]   = L"Local\\RawCam.VirtualCamera.v1.mutex";

// Kept in lock step with desktop/src/RawCam.App/VirtualCameraFeeder.cs.
#pragma pack(push, 4)
struct SharedHeader
{
    DWORD magic;
    DWORD version;
    DWORD width;
    DWORD height;
    DWORD stride;         // bytes per row of BGRA
    DWORD fps;
    DWORD sequence;       // incremented after each complete frame is published
    DWORD bufferIndex;    // which of the two buffers was just written
    DWORD state;          // 0 = idle, 1 = live
    DWORD updatedAtMs;    // GetTickCount() of the last publish
    DWORD lastReadMs;     // GetTickCount() of the last frame a consumer took
    DWORD reserved[5];
};
#pragma pack(pop)

static const DWORD kHeaderBytes = sizeof(SharedHeader);
static_assert(sizeof(SharedHeader) == 64, "shared header must stay 64 bytes");

//------------------------------------------------------------------------------
// Shared memory reader
//------------------------------------------------------------------------------

class FrameSource
{
public:
    ~FrameSource() { Close(); }

    bool Open()
    {
        Close();
        // Read/write: the filter records when it last consumed a frame so the
        // feeder can skip copying entirely while nothing is watching.
        m_mapping = OpenFileMappingW(FILE_MAP_READ | FILE_MAP_WRITE, FALSE, kMappingName);
        if (!m_mapping) return false;

        m_view = MapViewOfFile(m_mapping, FILE_MAP_READ | FILE_MAP_WRITE, 0, 0, 0);
        if (!m_view)
        {
            CloseHandle(m_mapping);
            m_mapping = nullptr;
            return false;
        }
        m_mutex = OpenMutexW(SYNCHRONIZE, FALSE, kMutexName);
        return true;
    }

    void Close()
    {
        if (m_view)    { UnmapViewOfFile(m_view);    m_view = nullptr; }
        if (m_mapping) { CloseHandle(m_mapping);     m_mapping = nullptr; }
        if (m_mutex)   { CloseHandle(m_mutex);       m_mutex = nullptr; }
    }

    bool IsOpen() const { return m_view != nullptr; }

    /// Copies the newest published frame into `dst` (BGRA, dstStride bytes/row).
    /// Returns false when there is nothing fresh to show.
    bool CopyFrame(BYTE* dst, DWORD dstStride, DWORD width, DWORD height, DWORD* srcWidth, DWORD* srcHeight)
    {
        if (!m_view) return false;

        if (m_mutex) WaitForSingleObject(m_mutex, 100);

        const SharedHeader* header = static_cast<const SharedHeader*>(m_view);
        bool ok = false;

        if (header->magic == kMagic)
        {
            // Stamp liveness even when there is no new frame: the feeder skips
            // copying entirely while nobody has consumed for a while, and this is
            // what tells it to start again.
            const_cast<SharedHeader*>(header)->lastReadMs = GetTickCount();
        }

        if (header->magic == kMagic && header->version == kVersion &&
            header->state == 1 && header->width > 0 && header->height > 0 &&
            header->width <=8192 && header->height <=8192 &&
            header->stride >= header->width * 4 &&
            header->sequence != m_lastSequence)
        {
            const DWORD bufferBytes = header->stride * header->height;
            const BYTE* base = static_cast<const BYTE*>(m_view) + kHeaderBytes;
            const BYTE* src  = base + header->bufferIndex * bufferBytes;

            if (header->width == width && header->height == height)
            {
                for (DWORD y = 0; y < height; y++)
                {
                    memcpy(dst + (long)y * dstStride,
                           src + (long)y * header->stride,
                           width * 4);
                }
            }
            else
            {
                BlitScaled(src, header->width, header->height, header->stride,
                           dst, width, height, dstStride);
            }

            m_lastSequence = header->sequence;
            if (srcWidth)  *srcWidth  = header->width;
            if (srcHeight) *srcHeight = header->height;
            ok = true;
        }

        if (m_mutex) ReleaseMutex(m_mutex);
        return ok;
    }

    /// True when the feeder has published something within the last second.
    bool IsLive() const
    {
        if (!m_view) return false;
        const SharedHeader* header = static_cast<const SharedHeader*>(m_view);
        return header->magic == kMagic && header->state == 1 &&
               (GetTickCount() - header->updatedAtMs) < 1500;
    }

    static void BlitScaled(const BYTE* src, DWORD sw, DWORD sh, DWORD srcStride,
                           BYTE* dst, DWORD dw, DWORD dh, DWORD dstStride);

private:
    void*     m_view      = nullptr;
    HANDLE    m_mapping   = nullptr;
    HANDLE    m_mutex     = nullptr;
    DWORD     m_lastSequence = 0;
};

/// Letterboxes the source into the destination, scaling with nearest neighbour.
void FrameSource::BlitScaled(const BYTE* src, DWORD sw, DWORD sh, DWORD srcStride,
                             BYTE* dst, DWORD dw, DWORD dh, DWORD dstStride)
{
    // Black background first: anything we do not cover stays "no signal".
    for (DWORD y = 0; y < dh; y++)
        memset(dst + (long)y * dstStride, 0, dw * 4);

    if (sw == 0 || sh == 0) return;

    const double scale = min(static_cast<double>(dw) / sw, static_cast<double>(dh) / sh);
    LONG ow = static_cast<LONG>(sw * scale);
    LONG oh = static_cast<LONG>(sh * scale);
    if (ow < 2) ow = 2;
    if (oh < 1) oh = 1;
    if (ow > (LONG)dw) ow = (LONG)dw;
    if (oh > (LONG)dh) oh = (LONG)dh;
    ow &= ~1;                                   // YUY2 needs an even width

    const LONG ox = ((LONG)dw - ow) / 2 & ~1;
    const LONG oy = ((LONG)dh - oh) / 2;

    for (LONG y = 0; y < oh; y++)
    {
        const DWORD sy = (DWORD)((long)y * sh / oh);
        const BYTE* s = src + (long)sy * srcStride;
        BYTE* d = dst + (long)(oy + y) * dstStride + ox * 4;
        for (LONG x = 0; x < ow; x++)
        {
            const DWORD sx = (DWORD)((long)x * sw / ow);
            const BYTE* p = s + (long)sx * 4;
            d[0] = p[0];
            d[1] = p[1];
            d[2] = p[2];
            d[3] = p[3];
            d += 4;
        }
    }
}

//------------------------------------------------------------------------------
// BGRA -> YUY2 (BT.601, limited range)
//------------------------------------------------------------------------------

static inline BYTE ClampByte(int v) { return (BYTE)(v < 0 ? 0 : (v > 255 ? 255 : v)); }

static void BgraToYuy2(const BYTE* src, DWORD sw, DWORD sh, DWORD srcStride,
                       BYTE* dst, DWORD dw, DWORD dh, DWORD dstStride)
{
    // The caller guarantees the source was scaled to exactly (dw, dh).
    for (DWORD y = 0; y < dh; y++)
    {
        const BYTE* s = src + (long)y * srcStride;
        BYTE* d = dst + (long)y * dstStride;

        for (DWORD x = 0; x + 1 < dw; x += 2)
        {
            const int b0 = s[x * 4 + 0], g0 = s[x * 4 + 1], r0 = s[x * 4 + 2];
            const int b1 = s[x * 4 + 4], g1 = s[x * 4 + 5], r1 = s[x * 4 + 6];

            const int y0 = (( 66 * r0 + 129 * g0 + 25 * b0 + 128) >> 8) + 16;
            const int y1 = (( 66 * r1 + 129 * g1 + 25 * b1 + 128) >> 8) + 16;

            const int bavg = (b0 + b1) / 2, gavg = (g0 + g1) / 2, ravg = (r0 + r1) / 2;
            const int u = ((-38 * ravg - 74 * gavg + 112 * bavg + 128) >> 8) + 128;
            const int v = ((112 * ravg - 94 * gavg - 18 * bavg + 128) >> 8) + 128;

            d[0] = ClampByte(y0);
            d[1] = ClampByte(u);
            d[2] = ClampByte(y1);
            d[3] = ClampByte(v);
            d += 4;
        }
    }
}

//------------------------------------------------------------------------------
// Output pin
//------------------------------------------------------------------------------

class CRawCamFilter;

class CRawCamStream : public CSourceStream, public IAMStreamConfig, public IKsPropertySet
{
public:
    CRawCamStream(HRESULT* phr, CSource* pFilter);
    ~CRawCamStream();

    // Adding COM interfaces beyond CSourceStream introduces further IUnknown
    // sub-objects that CBasePin's implementation does not cover, so the class
    // must supply its own — this is the documented DirectShow pattern
    // (see CDynamicOutputPin, which does exactly this for IPinFlowControl).
    DECLARE_IUNKNOWN

    // CSourceStream
    HRESULT GetMediaType(int iPosition, CMediaType* pMediaType) override;
    HRESULT CheckMediaType(const CMediaType* pMediaType) override;
    HRESULT SetMediaType(const CMediaType* pMediaType) override;
    HRESULT DecideBufferSize(IMemAllocator* pAlloc, ALLOCATOR_PROPERTIES* pRequest) override;
    HRESULT FillBuffer(IMediaSample* pSample) override;
    HRESULT OnThreadCreate() override;
    HRESULT OnThreadDestroy() override;

    // CUnknown / CBasePin
    STDMETHODIMP NonDelegatingQueryInterface(REFIID riid, void** ppv) override;

    // IAMStreamConfig
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE* pmt) override;
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** ppmt) override;
    STDMETHODIMP GetNumberOfCapabilities(int* piCount, int* piSize) override;
    STDMETHODIMP GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC) override;

    // IKsPropertySet — hosts (ffmpeg in particular) refuse to use a capture pin
    // that cannot answer "which category of pin are you?".
    STDMETHODIMP Set(REFGUID guidPropSet, DWORD dwPropID, LPVOID pInstanceData,
                     DWORD cbInstanceData, LPVOID pPropData, DWORD cbPropData) override;
    STDMETHODIMP Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID pInstanceData,
                     DWORD cbInstanceData, LPVOID pPropData, DWORD cbPropData,
                     DWORD* pcbReturned) override;
    STDMETHODIMP QuerySupported(REFGUID guidPropSet, DWORD dwPropID,
                                DWORD* pTypeSupport) override;

private:
    HRESULT CurrentFormat(int* width, int* height, int* fps) const;
    void    FillYuy2(BYTE* dst, DWORD width, DWORD height, DWORD stride);

    FrameSource m_source;
    int         m_width  = 1280;
    int         m_height = 720;
    int         m_fps    = 30;
    bool        m_formatLocked = false;
    LONGLONG    m_sampleTime = 0;
    BYTE*       m_scratch = nullptr;      // BGRA staging buffer
    DWORD       m_scratchBytes = 0;
};

CRawCamStream::CRawCamStream(HRESULT* phr, CSource* pFilter)
    : CSourceStream(NAME("RawCamStream"), phr, pFilter, L"Output")
{
}

CRawCamStream::~CRawCamStream()
{
    delete[] m_scratch;
}

STDMETHODIMP CRawCamStream::NonDelegatingQueryInterface(REFIID riid, void** ppv)
{
    if (riid == __uuidof(IAMStreamConfig))
        return GetInterface(static_cast<IAMStreamConfig*>(this), ppv);
    if (riid == __uuidof(IKsPropertySet))
        return GetInterface(static_cast<IKsPropertySet*>(this), ppv);
    return CSourceStream::NonDelegatingQueryInterface(riid, ppv);
}

STDMETHODIMP CRawCamStream::Set(REFGUID, DWORD, LPVOID, DWORD, LPVOID, DWORD)
{
    return E_NOTIMPL;              // read-only device, nothing to set
}

STDMETHODIMP CRawCamStream::Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID,
                                DWORD, LPVOID pPropData, DWORD cbPropData,
                                DWORD* pcbReturned)
{
    if (guidPropSet != AMPROPSETID_Pin || dwPropID != AMPROPERTY_PIN_CATEGORY)
        return E_NOTIMPL;

    if (!pPropData || cbPropData < sizeof(GUID)) return E_POINTER;
    *static_cast<GUID*>(pPropData) = PIN_CATEGORY_CAPTURE;
    if (pcbReturned) *pcbReturned = sizeof(GUID);
    return S_OK;
}

STDMETHODIMP CRawCamStream::QuerySupported(REFGUID guidPropSet, DWORD dwPropID,
                                           DWORD* pTypeSupport)
{
    if (guidPropSet != AMPROPSETID_Pin || dwPropID != AMPROPERTY_PIN_CATEGORY)
        return E_NOTIMPL;
    if (pTypeSupport) *pTypeSupport = KSPROPERTY_SUPPORT_GET;
    return S_OK;
}

HRESULT CRawCamStream::OnThreadCreate()
{
    m_sampleTime = 0;
    m_source.Open();
    return NOERROR;
}

HRESULT CRawCamStream::OnThreadDestroy()
{
    m_source.Close();
    return NOERROR;
}

HRESULT CRawCamStream::CurrentFormat(int* width, int* height, int* fps) const
{
    if (!m_formatLocked)
    {
        *width  = m_source.IsOpen() ? m_width  : 1280;
        *height = m_source.IsOpen() ? m_height : 720;
        *fps    = m_fps;
    }
    else
    {
        *width = m_width; *height = m_height; *fps = m_fps;
    }
    return NOERROR;
}

static void BuildVideoType(CMediaType* pmt, int width, int height, int fps)
{
    pmt->SetType(&MEDIATYPE_Video);
    pmt->SetFormatType(&FORMAT_VideoInfo);
    pmt->SetTemporalCompression(FALSE);
    pmt->SetSampleSize(width * height * 2);

    VIDEOINFOHEADER* pvi = reinterpret_cast<VIDEOINFOHEADER*>(
        pmt->AllocFormatBuffer(sizeof(VIDEOINFOHEADER)));
    if (!pvi) return;
    ZeroMemory(pvi, sizeof(VIDEOINFOHEADER));

    pvi->rcSource.left = 0;
    pvi->rcSource.top = 0;
    pvi->rcSource.right = width;
    pvi->rcSource.bottom = height;
    pvi->rcTarget = pvi->rcSource;
    pvi->AvgTimePerFrame = kUnitsPerSecond / (fps > 0 ? fps : 30);
    pvi->dwBitRate = width * height * 16ULL * (fps > 0 ? fps : 30);
    pvi->bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    pvi->bmiHeader.biWidth = width;
    pvi->bmiHeader.biHeight = height;
    pvi->bmiHeader.biPlanes = 1;
    pvi->bmiHeader.biBitCount = 16;
    pvi->bmiHeader.biCompression = MAKEFOURCC('Y', 'U', 'Y', '2');
    pvi->bmiHeader.biSizeImage = width * height * 2;

    pmt->SetSubtype(&MEDIASUBTYPE_YUY2);
}

HRESULT CRawCamStream::GetMediaType(int iPosition, CMediaType* pMediaType)
{
    if (iPosition < 0) return E_INVALIDARG;
    if (iPosition > 0) return VFW_S_NO_MORE_TYPES;

    int width, height, fps;
    CurrentFormat(&width, &height, &fps);
    BuildVideoType(pMediaType, width, height, fps);
    return NOERROR;
}

HRESULT CRawCamStream::CheckMediaType(const CMediaType* pMediaType)
{
    if (!pMediaType) return E_POINTER;
    if (*pMediaType->Type() != MEDIATYPE_Video) return E_FAIL;
    if (*pMediaType->Subtype() != MEDIASUBTYPE_YUY2) return E_FAIL;
    if (*pMediaType->FormatType() != FORMAT_VideoInfo) return E_FAIL;

    const VIDEOINFOHEADER* pvi =
        reinterpret_cast<const VIDEOINFOHEADER*>(pMediaType->Format());
    if (!pvi) return E_FAIL;
    if (pvi->bmiHeader.biBitCount != 16) return E_FAIL;
    if (pvi->bmiHeader.biWidth < 16 || pvi->bmiHeader.biHeight < 16) return E_FAIL;
    if (abs(pvi->bmiHeader.biWidth) & 1) return E_FAIL;      // YUY2 needs even width
    return NOERROR;
}

HRESULT CRawCamStream::SetMediaType(const CMediaType* pMediaType)
{
    const VIDEOINFOHEADER* pvi =
        reinterpret_cast<const VIDEOINFOHEADER*>(pMediaType->Format());
    if (pvi)
    {
        m_width  = abs(pvi->bmiHeader.biWidth);
        m_height = abs(pvi->bmiHeader.biHeight);
        if (pvi->AvgTimePerFrame > 0)
            m_fps = (int)(kUnitsPerSecond / pvi->AvgTimePerFrame);
        m_formatLocked = true;
    }
    return CSourceStream::SetMediaType(pMediaType);
}

HRESULT CRawCamStream::DecideBufferSize(IMemAllocator* pAlloc, ALLOCATOR_PROPERTIES* pRequest)
{
    if (!pAlloc || !pRequest) return E_POINTER;

    VIDEOINFOHEADER* pvi =
        reinterpret_cast<VIDEOINFOHEADER*>(m_mt.Format());
    if (!pvi) return E_UNEXPECTED;

    const long imageSize = pvi->bmiHeader.biSizeImage;
    pRequest->cbBuffer = max(pRequest->cbBuffer, imageSize);
    pRequest->cBuffers = max(pRequest->cBuffers, 2L);

    ALLOCATOR_PROPERTIES actual;
    HRESULT hr = pAlloc->SetProperties(pRequest, &actual);
    if (FAILED(hr)) return hr;

    if (actual.cbBuffer < pRequest->cbBuffer) return E_FAIL;
    return NOERROR;
}

void CRawCamStream::FillYuy2(BYTE* dst, DWORD width, DWORD height, DWORD stride)
{
    const DWORD bytes = width * height * 4;
    if (!m_scratch || m_scratchBytes < bytes)
    {
        delete[] m_scratch;
        m_scratch = new BYTE[bytes];
        m_scratchBytes = bytes;
    }

    DWORD srcWidth = 0, srcHeight = 0;
    if (m_source.CopyFrame(m_scratch, width * 4, width, height, &srcWidth, &srcHeight))
    {
        BgraToYuy2(m_scratch, width, height, width * 4, dst, width, height, stride);
        return;
    }

    // No signal: black picture, still delivered at the negotiated rate.
    for (DWORD y = 0; y < height; y++)
    {
        BYTE* d = dst + (long)y * stride;
        for (DWORD x = 0; x + 1 < width; x += 2)
        {
            d[0] = 16; d[1] = 128; d[2] = 16; d[3] = 128;
            d += 4;
        }
    }
}

HRESULT CRawCamStream::FillBuffer(IMediaSample* pSample)
{
    BYTE* pData = nullptr;
    HRESULT hr = pSample->GetPointer(&pData);
    if (FAILED(hr)) return hr;
    if (!pData) return E_POINTER;

    VIDEOINFOHEADER* pvi = reinterpret_cast<VIDEOINFOHEADER*>(m_mt.Format());
    if (!pvi) return E_UNEXPECTED;

    const DWORD width  = (DWORD)abs(pvi->bmiHeader.biWidth);
    const DWORD height = (DWORD)abs(pvi->bmiHeader.biHeight);
    const DWORD stride = width * 2;
    if ((DWORD)pSample->GetSize() < stride * height) return E_FAIL;

    // Pace to the negotiated frame rate, but wake as soon as a fresh frame lands
    // so we never add a frame of latency for nothing.
    const int fps = m_fps > 0 ? m_fps : 30;
    const DWORD intervalMs = (DWORD)max(1, 1000 / fps);
    const DWORD start = GetTickCount();
    for (;;)
    {
        if (GetTickCount() - start >= intervalMs) break;
        Sleep(1);
    }

    FillYuy2(pData, width, height, stride);

    LONGLONG rtStart = m_sampleTime;
    LONGLONG rtStop  = rtStart + pvi->AvgTimePerFrame;
    pSample->SetTime(&rtStart, &rtStop);
    pSample->SetSyncPoint(TRUE);
    pSample->SetDiscontinuity(FALSE);
    pSample->SetPreroll(FALSE);
    m_sampleTime = rtStop;

    return NOERROR;
}

//------------------------------------------------------------------------------
// IAMStreamConfig
//------------------------------------------------------------------------------

STDMETHODIMP CRawCamStream::SetFormat(AM_MEDIA_TYPE* pmt)
{
    if (!pmt) return E_POINTER;
    CMediaType type(*pmt);
    HRESULT hr = CheckMediaType(&type);
    if (FAILED(hr)) return VFW_E_TYPE_NOT_ACCEPTED;

    // Applications call this before connecting the pin; record the choice and
    // let the normal negotiation pick it up.
    VIDEOINFOHEADER* pvi = reinterpret_cast<VIDEOINFOHEADER*>(type.Format());
    if (pvi)
    {
        m_width  = abs(pvi->bmiHeader.biWidth);
        m_height = abs(pvi->bmiHeader.biHeight);
        if (pvi->AvgTimePerFrame > 0)
            m_fps = (int)(kUnitsPerSecond / pvi->AvgTimePerFrame);
        m_formatLocked = true;
    }
    return S_OK;
}

STDMETHODIMP CRawCamStream::GetFormat(AM_MEDIA_TYPE** ppmt)
{
    if (!ppmt) return E_POINTER;
    *ppmt = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE));
    if (!*ppmt) return E_OUTOFMEMORY;
    ZeroMemory(*ppmt, sizeof(AM_MEDIA_TYPE));

    CMediaType type;
    int width, height, fps;
    CurrentFormat(&width, &height, &fps);
    BuildVideoType(&type, width, height, fps);

    (*ppmt)->majortype = type.majortype;
    (*ppmt)->subtype = type.subtype;
    (*ppmt)->bFixedSizeSamples = type.bFixedSizeSamples;
    (*ppmt)->bTemporalCompression = type.bTemporalCompression;
    (*ppmt)->lSampleSize = type.lSampleSize;
    (*ppmt)->formattype = type.formattype;
    (*ppmt)->pUnk = nullptr;
    (*ppmt)->cbFormat = type.FormatLength();
    (*ppmt)->pbFormat = (BYTE*)CoTaskMemAlloc(type.FormatLength());
    if (!(*ppmt)->pbFormat)
    {
        CoTaskMemFree(*ppmt);
        *ppmt = nullptr;
        return E_OUTOFMEMORY;
    }
    memcpy((*ppmt)->pbFormat, type.Format(), type.FormatLength());
    return S_OK;
}

STDMETHODIMP CRawCamStream::GetNumberOfCapabilities(int* piCount, int* piSize)
{
    if (!piCount || !piSize) return E_POINTER;
    *piCount = 1;
    *piSize = sizeof(VIDEO_STREAM_CONFIG_CAPS);
    return S_OK;
}

STDMETHODIMP CRawCamStream::GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC)
{
    if (!ppmt || !pSCC) return E_POINTER;
    if (iIndex != 0) return E_INVALIDARG;

    int width, height, fps;
    CurrentFormat(&width, &height, &fps);

    HRESULT hr = GetFormat(ppmt);
    if (FAILED(hr)) return hr;

    VIDEO_STREAM_CONFIG_CAPS* caps = reinterpret_cast<VIDEO_STREAM_CONFIG_CAPS*>(pSCC);
    ZeroMemory(caps, sizeof(*caps));
    caps->guid = FORMAT_VideoInfo;
    caps->InputSize.cx = width;
    caps->InputSize.cy = height;
    caps->MinCroppingSize = caps->MaxCroppingSize = caps->InputSize;
    caps->CropGranularityX = caps->CropGranularityY = 1;
    caps->CropAlignX = caps->CropAlignY = 1;
    caps->MinOutputSize = caps->MaxOutputSize = caps->InputSize;
    caps->OutputGranularityX = caps->OutputGranularityY = 1;
    caps->StretchTapsX = caps->StretchTapsY = 0;
    caps->ShrinkTapsX = caps->ShrinkTapsY = 0;
    caps->MinFrameInterval = kUnitsPerSecond / 60;
    caps->MaxFrameInterval = kUnitsPerSecond / 5;
    caps->MinBitsPerSecond = width * height * 16ULL * 5;
    caps->MaxBitsPerSecond = width * height * 16ULL * 60;
    return S_OK;
}

//------------------------------------------------------------------------------
// Filter
//------------------------------------------------------------------------------

class CRawCamFilter : public CSource
{
public:
    static CUnknown* WINAPI CreateInstance(LPUNKNOWN pUnk, HRESULT* phr);

    CRawCamFilter(LPUNKNOWN pUnk, HRESULT* phr);
    ~CRawCamFilter() = default;
};

CRawCamFilter::CRawCamFilter(LPUNKNOWN pUnk, HRESULT* phr)
    : CSource(NAME("RawCamVirtualCamera"), pUnk, CLSID_RawCamVirtualCamera, phr)
{
    HRESULT hr = NOERROR;
    auto* stream = new CRawCamStream(&hr, this);
    if (FAILED(hr))
    {
        delete stream;
        if (phr) *phr = hr;
    }
}

CUnknown* WINAPI CRawCamFilter::CreateInstance(LPUNKNOWN pUnk, HRESULT* phr)
{
    auto* filter = new (std::nothrow) CRawCamFilter(pUnk, phr);
    if (!filter && phr) *phr = E_OUTOFMEMORY;
    return filter;
}

//------------------------------------------------------------------------------
// Registration
//
// Written to HKCU\Software\Classes so the filter can be installed without
// elevation; HKCR merges that hive, so CoCreateInstance and the System Device
// Enumerator both find it.
//------------------------------------------------------------------------------

static const WCHAR kFilterName[] = L"RawCam Virtual Camera";

static LONG SetRegValue(HKEY root, const WCHAR* subKey, const WCHAR* valueName,
                        const WCHAR* data)
{
    HKEY key = nullptr;
    LONG result = RegCreateKeyExW(root, subKey, 0, nullptr, REG_OPTION_NON_VOLATILE,
                                  KEY_WRITE, nullptr, &key, nullptr);
    if (result != ERROR_SUCCESS) return result;
    result = RegSetValueExW(key, valueName, 0, REG_SZ,
                            reinterpret_cast<const BYTE*>(data),
                            static_cast<DWORD>((wcslen(data) + 1) * sizeof(WCHAR)));
    RegCloseKey(key);
    return result;
}

static LONG DeleteRegTree(HKEY root, const WCHAR* subKey)
{
    return RegDeleteTreeW(root, subKey);
}

static WCHAR CLSID_STRING[64];

static void GuidToString(const GUID& guid, WCHAR* out, size_t count)
{
    swprintf_s(out, count,
               L"{%08lX-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X}",
               guid.Data1, guid.Data2, guid.Data3,
               guid.Data4[0], guid.Data4[1], guid.Data4[2], guid.Data4[3],
               guid.Data4[4], guid.Data4[5], guid.Data4[6], guid.Data4[7]);
}

static HRESULT RegisterFilter(BOOL install)
{
    HKEY root = HKEY_CURRENT_USER;
    const WCHAR* classes = L"Software\\Classes\\";

    WCHAR clsid[64];
    GuidToString(CLSID_RawCamVirtualCamera, clsid, 64);
    wcscpy_s(CLSID_STRING, clsid);

    WCHAR modulePath[MAX_PATH];
    {
        // g_hInst is not reliably initialised when DllRegisterServer runs (it is
        // written from DllMain, which a registration call can race), so resolve
        // this module from an address we know lives inside it.
        HMODULE self = nullptr;
        if (!GetModuleHandleExW(
                GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                reinterpret_cast<LPCTSTR>(&RegisterFilter), &self) || !self)
        {
            return E_FAIL;
        }
        if (!GetModuleFileNameW(self, modulePath, MAX_PATH)) return E_FAIL;
    }

    if (!install)
    {
        WCHAR key[320];
        swprintf_s(key, L"%sCLSID\\%s", classes, clsid);
        DeleteRegTree(root, key);

        // Video input device category instance
        swprintf_s(key, L"%sCLSID\\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\\Instance\\%s",
                   classes, clsid);
        DeleteRegTree(root, key);
        return S_OK;
    }

    WCHAR key[320];
    LONG result;

    swprintf_s(key, L"%sCLSID\\%s", classes, clsid);
    result = SetRegValue(root, key, nullptr, kFilterName);
    if (result != ERROR_SUCCESS) return HRESULT_FROM_WIN32(result);

    WCHAR inproc[340];
    swprintf_s(inproc, L"%s\\InprocServer32", key);
    result = SetRegValue(root, inproc, nullptr, modulePath);
    if (result != ERROR_SUCCESS) return HRESULT_FROM_WIN32(result);
    result = SetRegValue(root, inproc, L"ThreadingModel", L"Both");
    if (result != ERROR_SUCCESS) return HRESULT_FROM_WIN32(result);

    // Advertise as a video capture device so ICreateDevEnum lists it.
    swprintf_s(key, L"%sCLSID\\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\\Instance\\%s",
               classes, clsid);
    result = SetRegValue(root, key, L"FriendlyName", kFilterName);
    if (result != ERROR_SUCCESS) return HRESULT_FROM_WIN32(result);
    result = SetRegValue(root, key, L"CLSID", clsid);
    if (result != ERROR_SUCCESS) return HRESULT_FROM_WIN32(result);

    return S_OK;
}

STDAPI DllRegisterServer()   { return RegisterFilter(TRUE); }
STDAPI DllUnregisterServer() { return RegisterFilter(FALSE); }

//------------------------------------------------------------------------------
// Factory
//------------------------------------------------------------------------------

const AMOVIESETUP_MEDIATYPE kPinMediaTypes[] =
{
    { &MEDIATYPE_Video, &MEDIASUBTYPE_YUY2 },
};

const AMOVIESETUP_PIN kPinSetup =
{
    const_cast<LPWSTR>(L"Output"),
    FALSE,          // not rendered
    TRUE,           // output pin
    FALSE,          // zero instances allowed
    FALSE,          // many instances
    nullptr, nullptr,
    1,
    kPinMediaTypes
};

const AMOVIESETUP_FILTER kFilterSetup =
{
    &CLSID_RawCamVirtualCamera,
    kFilterName,
    MERIT_DO_NOT_USE,
    1,
    &kPinSetup
};

CFactoryTemplate g_Templates[] =
{
    { kFilterName, &CLSID_RawCamVirtualCamera, CRawCamFilter::CreateInstance, nullptr, &kFilterSetup }
};

int g_cTemplates = sizeof(g_Templates) / sizeof(g_Templates[0]);
