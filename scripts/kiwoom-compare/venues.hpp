#pragma once
#include <algorithm>
#include <array>
#include <cstdint>
#include <map>
#include <set>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace lab {
struct Subscription { std::wstring screen, codes, fids; };
inline bool liveServer(const std::wstring& koa, const std::wstring& login) {
    return (koa.empty() || koa==L"0") && (login.empty() || login==L"0");
}
inline const std::array<std::string,3> venues{"KRX","NXT","INTEGRATED"};
inline const std::array<std::string,3> suffix{"","_NX","_AL"};
inline const std::vector<int> trades{20,10,15,13,14,27,28,11,16,17,18,25};
inline const std::vector<int> books=[] {
    std::vector<int> fields{21};
    for (int i=0;i<10;i++) for (int fid : {41,61,51,71}) fields.push_back(fid+i);
    for (int i=0;i<10;i++) for (int fid : {81,91}) fields.push_back(fid+i);
    fields.insert(fields.end(),{121,122,125,126});
    return fields;
}();

inline std::string ascii(const std::wstring& raw) {
    std::string out;
    for (auto c:raw) {
        if (c < 32 || c > 126 || c==L',') throw std::invalid_argument("unexpected OCX field");
        out.push_back(static_cast<char>(c));
    }
    auto start=out.find_first_not_of(' ');
    return start==std::string::npos?"":out.substr(start,out.find_last_not_of(' ')-start+1);
}
inline bool digits(const std::string& s) {
    return !s.empty() && s.find_first_not_of("0123456789")==std::string::npos;
}
inline bool validTime(const std::string& t, size_t channel) {
    if (t.size()!=6 || !digits(t) || t[2]>'5' || t[4]>'5') return false;
    return channel==0 ? t>="090000" && t<"153100" : t>="080000" && t<"200100";
}

class Routes {
    std::map<std::string,size_t> keys;
public:
    std::array<Subscription,3> subscriptions{};
    Routes(const std::vector<std::string>& codes,const std::wstring& market) {
        std::set<std::string> eligible;
        std::wistringstream listing(market);
        std::wstring ticker;
        while (std::getline(listing,ticker,L';')) eligible.insert(ascii(ticker));
        if (codes.size()!=10 || std::set<std::string>(codes.begin(),codes.end()).size()!=10)
            throw std::invalid_argument("Expected 10 unique symbols");
        std::wstring fids=L"9081";
        for (const auto* fields : {&trades,&books})
            for (auto fid:*fields) fids+=L";"+std::to_wstring(fid);
        for (size_t i=0;i<venues.size();++i) {
            auto& sub=subscriptions[i];
            sub.screen=std::to_wstring(8101+i);
            sub.fids=fids;
            for (const auto& code:codes) {
                if (code.size()!=6 || !digits(code) || !eligible.count(code))
                    throw std::invalid_argument("Check NXT eligibility in symbols.txt: "+code);
                const auto key=code+suffix[i];
                keys.emplace(key,i);
                if (!sub.codes.empty()) sub.codes+=L';';
                sub.codes+=std::wstring(key.begin(),key.end());
            }
        }
    }
    // The read function must use the original BSTR supplied by the OCX, including any suffix.
    template<class Read>
    std::string row(const std::string& raw,bool book,std::int64_t us,int day,
                    std::array<std::uint64_t,3>& seq, Read read) const {
        auto key=raw;
        if (!key.empty() && (key.front()=='A'||key.front()=='Q')) key.erase(0,1);
        const auto found=keys.find(key);
        if (found==keys.end()) throw std::invalid_argument("unexpected callback key");
        auto i=found->second;
        const auto& fids=book?books:trades;
        auto t=ascii(read(fids.front()));
        if (digits(t) && t.size()<6) t.insert(0,6-t.size(),'0');
        if (!digits(t) || t.size()!=6 || t[2]>'5' || t[4]>'5' || t>="240000")
            throw std::invalid_argument("invalid exchange time");
        if (!validTime(t,i)) return {};
        std::string record=venues[i]+","+(book?"B":"T")+","+std::to_string(seq[i]+1)+","+
            std::to_string(us)+","+std::to_string(day)+","+key.substr(0,6)+","+t;
        for (size_t k=1;k<fids.size();++k) {
            auto value=ascii(read(fids[k]));
            auto sign=!value.empty() && (value[0]=='-'||value[0]=='+');
            if (!value.empty() && (!digits(value.substr(sign)) || value.size()>17u+sign))
                throw std::invalid_argument("invalid numeric field");
            if (!book && k<=2 && value.find_first_not_of("+-0")==std::string::npos)
                throw std::invalid_argument("missing trade price or quantity");
            record+=","+value;
        }
        auto venue=book?"":ascii(read(9081));
        if (venue.size()>16 || venue.find_first_not_of("0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_-")!=std::string::npos)
            throw std::invalid_argument("unknown execution venue format");
        ++seq[i];
        return record+","+raw+","+venue+"\n";
    }
};
} // namespace lab
