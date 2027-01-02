#include "ocx.hpp"
#include <conio.h>
#include <filesystem>
#include <fstream>
#include <iostream>

namespace fs = std::filesystem;
namespace {
struct Stamp { std::int64_t us; int date; int hour; };
Stamp now() {
    FILETIME utc{};
    GetSystemTimePreciseAsFileTime(&utc);
    ULARGE_INTEGER t{};
    t.LowPart=utc.dwLowDateTime;
    t.HighPart=utc.dwHighDateTime;
    const auto us=static_cast<std::int64_t>((t.QuadPart-116444736000000000ULL)/10);
    t.QuadPart+=9ULL*3600*10000000;
    FILETIME korea{t.LowPart,t.HighPart};
    SYSTEMTIME k{};
    if (!FileTimeToSystemTime(&korea,&k)) throw std::runtime_error("clock");
    return {us,k.wYear*10000+k.wMonth*100+k.wDay,k.wHour};
}

bool pump() {
    MSG msg{};
    for (int i=0;i<256 && PeekMessageW(&msg,nullptr,0,0,PM_REMOVE);++i) {
        if (msg.message==WM_QUIT) return false;
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    if (_kbhit() && _getch()==27) return false;
    MsgWaitForMultipleObjects(0,nullptr,FALSE,10,QS_ALLINPUT);
    return true;
}

void save(const fs::path& file,const std::string& body) {
    auto temp=file;
    temp+=".tmp";
    std::ofstream out(temp,std::ios::binary);
    out.exceptions(std::ios::failbit|std::ios::badbit);
    out<<body;
    out.close();
    fs::rename(temp,file);
}

void run(HWND window) {
    std::ifstream input("symbols.txt");
    std::vector<std::string> codes;
    std::string code, roster;
    while (input>>code) { codes.push_back(code); roster+=code+"\n"; }
    if (codes.size()!=10) throw std::runtime_error("Check symbols.txt");
    long login=-999;
    bool failed=false, reading=false;
    lab::Kiwoom api;
    auto& sink=api.attach(window);
    sink.error=[&](BSTR,BSTR,BSTR,bool){ failed=true; };
    sink.login=[&](long result){ login=result; };
    if (api.login()!=0) throw std::runtime_error("CommConnect");
    while (login==-999 && !failed && pump()) {}
    if (failed || login!=0 || !api.connected() || !api.isLive())
        throw std::runtime_error("Live server not confirmed");
    lab::Routes routes(codes,api.eligible());
    const auto started=now();
    if (started.hour>20) throw std::runtime_error("Outside capture window");
    fs::create_directories("captures");
    const auto folder=fs::path("captures")/("compare_"+std::to_string(started.us));
    if (!fs::create_directory(folder)) throw std::runtime_error("Session already exists");
    std::array<std::uint64_t,3> seq{};
    std::uint64_t outside=0;
    std::ofstream out(folder/"events.csv",std::ios::binary);
    out.exceptions(std::ios::failbit|std::ios::badbit);
    std::string pending;
    // Only copy fields on the OCX thread. Flush batches after returning to the message loop.
    sink.data=[&](BSTR key,BSTR type,BSTR) {
        if (failed || !key || !type) return;
        std::wstring kind(type,SysStringLen(type));
        bool book=kind==L"주식호가잔량";
        if (!book && kind!=L"주식체결") return;
        if (reading) { failed=true; return; }
        reading=true;
        const auto stamp=now();
        if (stamp.date!=started.date) { failed=true; return; }
        auto row=routes.row(lab::ascii(std::wstring(key,SysStringLen(key))),book,stamp.us,stamp.date,seq,
                            [&](int fid){ return api.readRaw(key,fid); });
        if (row.empty()) ++outside;
        else pending+=row;
        reading=false;
        if (pending.size()>8*1024*1024) failed=true;
    };
    sink.login=[&](long){ failed=true; };
    struct Detach { lab::Events& sink; ~Detach(){ sink.data={}; } } detach{sink};
    for (size_t i=0;i<3;++i) {
        auto rc=api.subscribe(routes.subscriptions[i]);
        std::cout<<lab::venues[i]<<" screen "<<8101+i<<" registration="<<rc<<std::endl;
        if (rc!=0 || failed) throw std::runtime_error("Subscription failed");
    }
    save(folder/"symbols.txt",roster);
    std::cout<<folder.string()<<" | ESC to finish. Registration does not guarantee data."<<std::endl;
    auto flush=GetTickCount64(), check=flush;
    while (!failed && pump()) {
        auto ms=GetTickCount64();
        if (ms-flush>=200 || pending.size()>=262144) {
            out<<pending<<std::flush;
            pending.clear();
            flush=ms;
        }
        if (ms-check>=2000) {
            if (!api.connected() || !api.isLive()) { failed=true; break; }
            std::cout<<"KRX "<<seq[0]<<" NXT "<<seq[1]<<" INTEGRATED "<<seq[2]
                     <<" outside "<<outside<<std::endl;
            auto stamp=now();
            if (stamp.date!=started.date || stamp.hour>20) break;
            check=ms;
        }
    }
    sink.data={};
    api.clearScreens();
    out<<pending;
    out.close();
    if (failed) {
        save(folder/"failed.txt","Capture incomplete\n");
        throw std::runtime_error("Capture incomplete. Check OCX, connection and callback keys.");
    }
    save(folder/"finish.txt",std::to_string(seq[0])+" "+std::to_string(seq[1])+" "+std::to_string(seq[2])+"\n");
}
}

int main() {
    HANDLE lock=CreateMutexW(nullptr,FALSE,L"Local\\Jay.KiwoomCollector.Mock");
    if (!lock || GetLastError()==ERROR_ALREADY_EXISTS) {
        std::cerr<<"Collector already running or lock unavailable. Do not stop a scheduled collector.\n";
        if (lock) CloseHandle(lock);
        return 1;
    }
    if (MessageBoxW(nullptr,L"예약 수집기와 다른 환경 및 별도 로그인으로 실전 시세만 비교합니다. 진행할까요?",
            L"10종목 KRX / NXT / 통합",MB_YESNO|MB_DEFBUTTON2|MB_ICONWARNING)!=IDYES) {
        CloseHandle(lock);
        return 2;
    }
    if (FAILED(OleInitialize(nullptr))) { CloseHandle(lock); return 1; }
    HWND parent=CreateWindowExW(0,L"STATIC",L"Kiwoom comparison",WS_OVERLAPPEDWINDOW,
            0,0,100,100,nullptr,nullptr,GetModuleHandleW(nullptr),nullptr);
    int result=0;
    try {
        if (!parent) throw std::runtime_error("OCX parent window");
        run(parent);
    } catch (const std::exception& ex) { std::cerr<<ex.what()<<std::endl; result=1; }
    if (parent) DestroyWindow(parent);
    OleUninitialize();
    CloseHandle(lock);
    return result;
}
