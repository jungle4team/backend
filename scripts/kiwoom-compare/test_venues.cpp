#include "venues.hpp"
#include <iostream>
#include <fstream>
#include <filesystem>

void check(bool ok) { if (!ok) throw std::runtime_error("comparison assertion failed"); }

int main(int argc, char** argv) {
    using namespace lab;
    std::ifstream in("symbols.txt");
    std::vector<std::string> symbols;
    std::string s, listing;
    while (in>>s) { symbols.push_back(s); listing+=s+";"; }
    std::wstring market(listing.begin(),listing.end());
    Routes routes(symbols,market);
    try { Routes bad(symbols,market.substr(7)); check(false); } catch (const std::invalid_argument&) {}
    auto duplicate=symbols;
    duplicate[0]=symbols[1];
    try { Routes bad(duplicate,market); check(false); } catch (const std::invalid_argument&) {}
    check(liveServer(L"0",L"") && !liveServer(L"1",L"0"));
    check(validTime("080000",1) && !validTime("080000",0) && !validTime("206000",2));
    check(books.size()==65 && trades.size()==12);
    std::array<std::uint64_t,3> seq{};
    std::string output;
    for (size_t i=0;i<3;i++) {
        auto& sub=routes.subscriptions[i];
        check(sub.screen==std::to_wstring(8101+i));
        check(std::count(sub.codes.begin(),sub.codes.end(),L';')==9);
        check(std::count(sub.fids.begin(),sub.fids.end(),L';')==77);
        for (const auto& symbol : symbols) {
            std::string key=(i==1?"A":"")+symbol+suffix[i];
            for (int t=0;t<(i==2?2:1);++t) {
                bool nxt=i==1 || (i==2 && t==1);
                output+=routes.row(key,false,1798592401000000LL,20261230,seq,[&](int fid) -> std::wstring {
                    if (fid==20) return L"100001";
                    if (fid==10) return nxt?L"-15890":L"+15880";
                    if (fid==15) return nxt?L"-2":L"+3";
                    if (fid==9081) return nxt?L"NXT":L"KRX";
                    return L"0";
                });
            }
            output+=routes.row(key,true,1798592401100000LL,20261230,seq,[&](int fid) -> std::wstring {
                if (fid==21) return L"100001";
                if (fid==41) return L"15900";
                if (fid==51) return L"15880";
                if (fid==61 || fid==71 || fid==121 || fid==125) return i==2?L"10":L"5";
                return L"0";
            });
        }
    }
    check(seq[0]==20 && seq[1]==20 && seq[2]==30);
    try { routes.row("010140_BAD",false,0,0,seq,[](int){return L"";}); check(false); }
    catch (const std::invalid_argument&) {}
    if (argc==2) {
        namespace fs=std::filesystem;
        fs::path root=fs::path(argv[1])/"compare_1798592400000000";
        check(fs::create_directories(root));
        fs::copy_file("symbols.txt",root/"symbols.txt");
        std::ofstream(root/"events.csv",std::ios::binary)<<output;
        std::ofstream(root/"finish.txt")<<"20 20 30\n";
    }
    std::cout<<"PASS 10 symbols x 3 routes, 70 events\n";
}
