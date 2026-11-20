#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <d3d11.h>
#include <dxgi.h>
#include <wrl/client.h>
#include <cstdio>
#include <cstdlib>

using Microsoft::WRL::ComPtr;

static int fail(const char *step, HRESULT hr) {
    std::printf("D3D11_FAIL step=%s hr=0x%08lx\n", step, static_cast<unsigned long>(hr));
    return 1;
}

static void pumpMessages() {
    MSG msg;
    while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
}

int main() {
    if (const wchar_t *report = _wgetenv(L"ANDROIDPC_D3D11_REPORT")) {
        FILE *stream = nullptr;
        if (_wfreopen_s(&stream, report, L"w", stdout) != 0) return 2;
        std::setvbuf(stdout, nullptr, _IONBF, 0);
    }

    const HINSTANCE module = GetModuleHandleW(nullptr);
    WNDCLASSW cls{};
    cls.lpfnWndProc = DefWindowProcW;
    cls.hInstance = module;
    cls.lpszClassName = L"AndroidPCDxvkProbe";
    if (!RegisterClassW(&cls))
        return fail("RegisterClassW", HRESULT_FROM_WIN32(GetLastError()));
    const HWND window = CreateWindowExW(WS_EX_TOPMOST, cls.lpszClassName, L"AndroidPC DXVK QA",
        WS_POPUP | WS_VISIBLE, 0, 0, 512, 512, nullptr, nullptr, module, nullptr);
    if (!window)
        return fail("CreateWindowExW", HRESULT_FROM_WIN32(GetLastError()));

    DXGI_SWAP_CHAIN_DESC desc{};
    desc.BufferDesc.Width = 512;
    desc.BufferDesc.Height = 512;
    desc.BufferDesc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.SampleDesc.Count = 1;
    desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    desc.BufferCount = 2;
    desc.OutputWindow = window;
    desc.Windowed = TRUE;
    desc.SwapEffect = DXGI_SWAP_EFFECT_DISCARD;

    ComPtr<IDXGISwapChain> swapchain;
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    const D3D_FEATURE_LEVEL request = D3D_FEATURE_LEVEL_11_0;
    D3D_FEATURE_LEVEL feature{};
    HRESULT hr = D3D11CreateDeviceAndSwapChain(nullptr, D3D_DRIVER_TYPE_HARDWARE,
        nullptr, 0, &request, 1, D3D11_SDK_VERSION, &desc, &swapchain, &device, &feature, &context);
    if (FAILED(hr)) return fail("D3D11CreateDeviceAndSwapChain", hr);

    ComPtr<IDXGIDevice> dxgiDevice;
    ComPtr<IDXGIAdapter> baseAdapter;
    ComPtr<IDXGIAdapter1> adapter;
    DXGI_ADAPTER_DESC1 info{};
    if (FAILED(hr = device.As(&dxgiDevice))) return fail("IDXGIDevice", hr);
    if (FAILED(hr = dxgiDevice->GetAdapter(&baseAdapter))) return fail("GetAdapter", hr);
    if (FAILED(hr = baseAdapter.As(&adapter))) return fail("IDXGIAdapter1", hr);
    if (FAILED(hr = adapter->GetDesc1(&info))) return fail("GetDesc1", hr);
    std::printf("D3D11_ADAPTER name=%ls vendor=0x%04x flags=0x%x feature=0x%x\n",
        info.Description, info.VendorId, info.Flags, static_cast<unsigned>(feature));
    if ((info.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) || info.VendorId == 0)
        return fail("hardware adapter", E_FAIL);

    ComPtr<ID3D11Texture2D> backBuffer;
    ComPtr<ID3D11RenderTargetView> view;
    if (FAILED(hr = swapchain->GetBuffer(0, IID_PPV_ARGS(&backBuffer)))) return fail("GetBuffer", hr);
    if (FAILED(hr = device->CreateRenderTargetView(backBuffer.Get(), nullptr, &view)))
        return fail("CreateRenderTargetView", hr);
    D3D11_TEXTURE2D_DESC stagingDesc{};
    backBuffer->GetDesc(&stagingDesc);
    stagingDesc.Usage = D3D11_USAGE_STAGING;
    stagingDesc.BindFlags = 0;
    stagingDesc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    stagingDesc.MiscFlags = 0;
    ComPtr<ID3D11Texture2D> staging;
    if (FAILED(hr = device->CreateTexture2D(&stagingDesc, nullptr, &staging)))
        return fail("CreateTexture2D(staging)", hr);

    // Known pairs of colors for the Xvfb pixel check.
    const float colors[][4] = {
        {0.f, 1.f, 0.f, 1.f},
        {1.f, 0.f, 1.f, 1.f},
    };
    const unsigned expectedColors[] = {0x00ff00, 0xff00ff};
    wchar_t inspectFlag[2]{};
    const bool inspectColors =
        GetEnvironmentVariableW(L"ANDROIDPC_D3D11_INSPECT_COLORS", inspectFlag, ARRAYSIZE(inspectFlag)) == 1
        && inspectFlag[0] == L'1';
    for (int colorIndex = 0; colorIndex < 2; ++colorIndex) {
        const auto &color = colors[colorIndex];
        for (int frame = 0; frame < 8; ++frame) {
            pumpMessages();
            context->ClearRenderTargetView(view.Get(), color);
            if (frame == 0) {
                context->CopyResource(staging.Get(), backBuffer.Get());
                D3D11_MAPPED_SUBRESOURCE mapped{};
                if (FAILED(hr = context->Map(staging.Get(), 0, D3D11_MAP_READ, 0, &mapped)))
                    return fail("Map(staging)", hr);
                const auto *pixel = static_cast<const unsigned char *>(mapped.pData)
                    + 256 * mapped.RowPitch + 256 * 4;
                const unsigned rgb = (pixel[2] << 16) | (pixel[1] << 8) | pixel[0];
                context->Unmap(staging.Get(), 0);
                std::printf("D3D11_READBACK rgb=#%06x\n", rgb);
                if (rgb != expectedColors[colorIndex]) return fail("backbuffer pixel", E_FAIL);
            }
            const int frameNumber = colorIndex * 8 + frame + 1;
            std::printf("D3D11_PRESENT_BEGIN frame=%d\n", frameNumber);
            if ((hr = swapchain->Present(1, 0)) != S_OK) return fail("Present", hr);
            std::printf("D3D11_PRESENT_RETURN frame=%d\n", frameNumber);
            Sleep(150);
        }
        if (inspectColors) {
            std::printf("D3D11_COLOR_HOLD rgb=#%06x\n", expectedColors[colorIndex]);
            // Keep the drawable alive while the X11 client reads the window and the root.
            for (int sample = 0; sample < 40; ++sample) {
                pumpMessages();
                Sleep(100);
            }
        }
    }
    std::puts("D3D11_PRESENT_OK frames=16");
    return 0;
}
