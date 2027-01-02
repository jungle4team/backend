#pragma once
// Adapted from the local Kiwoom collector. Only login and real-time data methods.
#include <windows.h>
#include "venues.hpp"
#include <atlbase.h>
#include <atlwin.h>
#include <atlcom.h>
#include <atlhost.h>
#include <ocidl.h>
#include <functional>
#include <iomanip>
#include <sstream>
#include <utility>

namespace lab {
// The ATL ActiveX host takes a module lock during CAxHostWindow construction.
// Our Win32 entry point owns the message loop, so use a plain module here.
class CollectorModule final : public ATL::CAtlModuleT<CollectorModule> {};
inline CollectorModule collectorModule;

inline void require(HRESULT hr, const char* step) {
    if (FAILED(hr)) {
        std::ostringstream out;
        out << step << " (HRESULT 0x" << std::hex << static_cast<unsigned long>(hr) << ")";
        throw std::runtime_error(out.str());
    }
}

// Resolve DISPIDs from the installed type library, without embedding the
// brokerage OCX or requiring it on the build machine.
inline DISPID resolve(ITypeInfo* info, const wchar_t* method) {
    DISPID id = DISPID_UNKNOWN;
    LPOLESTR name = const_cast<LPOLESTR>(method);
    require(info->GetIDsOfNames(&name,1,&id), "Open API+ event name");
    return id;
}

class Events final : public IDispatch {
    LONG refs_ = 1;
public:
    IID iid{};
    DISPID connected{}, real{};

    std::function<void(long)> login;
    std::function<void(BSTR,BSTR,BSTR)> data;
    std::function<void(BSTR,BSTR,BSTR,bool)> error;

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id, void** object) override {
        if (!object) return E_POINTER;
        *object = nullptr;
        if (id != IID_IUnknown && id != IID_IDispatch && id != iid) return E_NOINTERFACE;
        *object = static_cast<IDispatch*>(this);
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return InterlockedIncrement(&refs_); }
    ULONG STDMETHODCALLTYPE Release() override {
        const auto n = InterlockedDecrement(&refs_);
        if (!n) delete this;
        return n;
    }
    HRESULT STDMETHODCALLTYPE GetTypeInfoCount(UINT* count) override {
        if (!count) return E_POINTER;
        *count = 0;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetTypeInfo(UINT,LCID,ITypeInfo**) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID,LPOLESTR*,UINT,LCID,DISPID*) override {
        return E_NOTIMPL;
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id,REFIID,LCID,WORD,DISPPARAMS* p,
                                     VARIANT*,EXCEPINFO*,UINT*) override {
        try {
            if (id == connected && login) {
                if (!p || p->cArgs != 1) throw std::runtime_error("OnEventConnect signature");
                ATL::CComVariant result;
                require(result.ChangeType(VT_I4,&p->rgvarg[0]),"OnEventConnect");
                login(result.lVal);
            } else if (id == real && data) {
                // IDispatch arguments arrive right-to-left. Read FIDs while
                // the OCX is still executing OnReceiveRealData.
                if (!p || p->cArgs != 3 || p->rgvarg[2].vt != VT_BSTR || p->rgvarg[1].vt != VT_BSTR)
                    throw std::runtime_error("OnReceiveRealData signature");
                const auto& raw = p->rgvarg[0];
                data(p->rgvarg[2].bstrVal,p->rgvarg[1].bstrVal,raw.vt == VT_BSTR ? raw.bstrVal : nullptr);
            }
        } catch (...) {
            // Never issue another COM read while unwinding a failed callback.
            if (error) {
                const auto arg=[&](UINT i) -> BSTR {
                    return id==real && p && p->rgvarg && i<p->cArgs && p->rgvarg[i].vt==VT_BSTR
                        ? p->rgvarg[i].bstrVal : nullptr;
                };
                bool recoverable=false;
                try { throw; }
                catch (const std::runtime_error&) { recoverable=id==real; }
                catch (...) {} // Allocation and unexpected failures are fatal.
                error(arg(2),arg(1),arg(0),recoverable);
            }
        }
        return S_OK;
    }
};

class Kiwoom {
    ATL::CAxWindow host_;
    ATL::CComPtr<IDispatch> api_;
    ATL::CComPtr<IConnectionPoint> connection_;
    Events* sink_ = nullptr;
    DWORD cookie_{};
    DISPID connect_{}, state_{}, special_{}, register_{}, remove_{}, get_{};
    std::vector<std::wstring> registered_;

    DISPID method(const wchar_t* name) {
        LPOLESTR key = const_cast<LPOLESTR>(name);
        DISPID result{};
        require(api_->GetIDsOfNames(IID_NULL,&key,1,LOCALE_USER_DEFAULT,&result),"Open API+ method");
        return result;
    }

    ATL::CComVariant call(DISPID methodId, VARIANT* args = nullptr, UINT count = 0) {
        DISPPARAMS params{args,nullptr,count,0};
        ATL::CComVariant result;
        require(api_->Invoke(methodId,IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,
                             &params,&result,nullptr,nullptr),"Open API+ Invoke");
        return result;
    }

    static long number(ATL::CComVariant value) {
        require(value.ChangeType(VT_I4),"Open API+ return code");
        return value.lVal;
    }
    static std::wstring str(const ATL::CComVariant& value) {
        if (value.vt != VT_BSTR || !value.bstrVal) return {};
        return {value.bstrVal, SysStringLen(value.bstrVal)};
    }

    void advise(REFCLSID clsid) {
        ATL::CComQIPtr<IProvideClassInfo> provider(api_);
        ATL::CComPtr<ITypeInfo> classInfo;
        if (!provider || FAILED(provider->GetClassInfo(&classInfo))) {
            ATL::CComPtr<ITypeInfo> dispatchInfo;
            ATL::CComPtr<ITypeLib> library;
            UINT index{};
            require(api_->GetTypeInfo(0,LOCALE_USER_DEFAULT,&dispatchInfo),"OCX type info");
            require(dispatchInfo->GetContainingTypeLib(&library,&index),"OCX type library");
            require(library->GetTypeInfoOfGuid(clsid,&classInfo),"OCX class info");
        }
        TYPEATTR* attr{};
        require(classInfo->GetTypeAttr(&attr),"GetTypeAttr");
        const UINT count = attr->cImplTypes;
        classInfo->ReleaseTypeAttr(attr);
        ATL::CComPtr<ITypeInfo> eventInfo;
        for (UINT i=0; i<count; ++i) {
            INT flags{};
            require(classInfo->GetImplTypeFlags(i,&flags),"GetImplTypeFlags");
            if (!(flags & IMPLTYPEFLAG_FSOURCE)) continue;
            HREFTYPE ref{};
            require(classInfo->GetRefTypeOfImplType(i,&ref),"GetRefTypeOfImplType");
            eventInfo.Release();
            require(classInfo->GetRefTypeInfo(ref,&eventInfo),"GetRefTypeInfo");
            if (flags & IMPLTYPEFLAG_FDEFAULT) break;
        }
        if (!eventInfo) throw std::runtime_error("키움 OCX 이벤트를 찾지 못했어.");
        require(eventInfo->GetTypeAttr(&attr),"GetTypeAttr events");
        sink_->iid = attr->guid;
        eventInfo->ReleaseTypeAttr(attr);
        sink_->connected = resolve(eventInfo,L"OnEventConnect");

        sink_->real = resolve(eventInfo,L"OnReceiveRealData");
        ATL::CComQIPtr<IConnectionPointContainer> container(api_);
        if (!container) throw std::runtime_error("키움 OCX 이벤트 연결을 지원하지 않아.");
        require(container->FindConnectionPoint(sink_->iid,&connection_),"FindConnectionPoint");
        require(connection_->Advise(sink_,&cookie_),"Advise");
    }

public:
    Kiwoom() = default;
    Kiwoom(const Kiwoom&) = delete;
    Kiwoom& operator=(const Kiwoom&) = delete;
    ~Kiwoom() { close(); }

    Events& attach(HWND parent) {
        using namespace ATL;
        static_assert(sizeof(CComVariant) == sizeof(VARIANT), "IDispatch VARIANT array layout");
        constexpr wchar_t progId[] = L"KHOPENAPI.KHOpenAPICtrl.1";
        CLSID clsid{};
        require(CLSIDFromProgID(progId,&clsid),"키움 Open API+ 모듈 설치 및 x86 등록 확인");
        if (!AtlAxWinInit()) throw std::runtime_error("ATL ActiveX 초기화 실패");
        RECT rect{0,0,2,2};
        if (!host_.Create(parent,rect,progId,WS_CHILD))
            throw std::runtime_error("키움 Open API+ 컨트롤 생성 실패. 모듈 설치를 확인해 줘.");
        require(host_.QueryControl(IID_IDispatch,reinterpret_cast<void**>(&api_)),"OCX IDispatch");
        connect_ = method(L"CommConnect");
        state_ = method(L"GetConnectState");
        special_ = method(L"KOA_Functions");
        register_ = method(L"SetRealReg");
        remove_ = method(L"DisconnectRealData");
        get_ = method(L"GetCommRealData");

        sink_ = new Events;
        advise(clsid);
        return *sink_;
    }

    void clearScreens() noexcept {
        for (const auto& screen : registered_) {
            try {
                ATL::CComVariant scr(screen.c_str());
                call(remove_,&scr,1);
            } catch (...) {}
        }
        registered_.clear();
    }
    void close() noexcept {
        if (sink_) {

            sink_->data = {};
            sink_->login = {};
            sink_->error = {};
        }
        clearScreens();
        if (connection_ && cookie_) connection_->Unadvise(cookie_);
        cookie_ = 0;
        connection_.Release();
        if (sink_) sink_->Release();
        sink_ = nullptr;
        api_.Release();
        if (host_.IsWindow()) host_.DestroyWindow();
    }

    long login() { return number(call(connect_)); }
    bool connected() { return number(call(state_)) == 1; }
    bool isLive() {
        ATL::CComVariant args[2]{ATL::CComVariant(L""),ATL::CComVariant(L"GetServerGubun")};
        auto koa=call(special_,args,2);
        ATL::CComVariant name(L"GetServerGubun");
        auto loginType=call(method(L"GetLoginInfo"),&name,1);
        return koa.vt==VT_BSTR && koa.bstrVal && loginType.vt==VT_BSTR && loginType.bstrVal &&
            liveServer(str(koa),str(loginType));
    }
    std::wstring eligible() {
        ATL::CComVariant arg(L"NXT");
        return str(call(method(L"GetCodeListByMarket"), &arg, 1));
    }
    long subscribe(const Subscription& sub) {
        ATL::CComVariant args[4]{ATL::CComVariant(L"0"),ATL::CComVariant(sub.fids.c_str()),
                                 ATL::CComVariant(sub.codes.c_str()),ATL::CComVariant(sub.screen.c_str())};
        registered_.push_back(sub.screen); // also clean up a partially failed registration
        const auto result = number(call(register_,args,4));
        return result;
    }

    ATL::CComVariant readField(BSTR code, int fid) {
        // Both input VARIANTs are borrowed. In particular the event owns code.
        VARIANT args[2]{};
        args[0].vt = VT_I4;
        args[0].lVal = fid;
        args[1].vt = VT_BSTR;
        args[1].bstrVal = code;
        return call(get_,args,2);
    }

    std::wstring readRaw(BSTR code,int fid) { return str(readField(code,fid)); }

};
} // namespace lab
