"""Generate an independent build tree. Do not patch the operator's installed collector."""
import argparse
import shutil
from pathlib import Path


def make_copy(source, destination):
    source, destination = source.resolve(), destination.resolve()
    if source in destination.parents or destination.exists():
        raise ValueError("choose a new destination outside the original tree")
    text = (source/"src/session.hpp").read_text(encoding="utf-8")
    edits = [
        ("/screenSize+1; }", "/screenSize+2; }"),
        ("    Source source_;", """    Source source_;
    Number operationReceived_{}, lastPulse_{};
    char operation_{};
    std::ofstream operationFile_;"""),
        ("        metrics.screens=0;\n        consecutiveErrors_=0;", """        metrics.screens=0;
        operation_=0;
        operationReceived_=0;
        consecutiveErrors_=0;"""),
        ("            const auto seq=metrics.sequence;", """            // Operation is a control signal. It has no symbol or market-data sequence.
            if (type && std::wstring_view(type, SysStringLen(type)) == L"장시작시간") {
                const auto value = source_.readRaw(key,215);
                const auto pos = value.find_first_not_of(L" \\t");
                if (pos!=value.npos && value.find_last_not_of(L" \\t")==pos &&
                    value[pos]>0 && value[pos]<128) {
                    operation_=static_cast<char>(value[pos]);
                    operationReceived_=Time::wall().epochUs;
                }
                return;
            }
            const auto seq=metrics.sequence;"""),
        ("        plan_=subscriptions(registration);", """        openOutput(operationFile_,disk->folder/"operation.csv");
        operationFile_<<"pulse_us,received_us,fid215\\n"<<std::flush;
        plan_=subscriptions(registration);
        plan_.push_back({L"9201", L"", L"215;20;214"});"""),
        ("        if (retrying()) return retryTimer();", """        if (retrying()) return retryTimer();
        if (listening() && stamp.epochUs-lastPulse_>=1000000) {
            operationFile_<<stamp.epochUs<<','<<operationReceived_<<',';
            if (operation_) operationFile_<<operation_;
            operationFile_<<'\\n'<<std::flush;
            lastPulse_=stamp.epochUs;
        }""")
    ]
    for old, new in edits:
        if text.count(old) != 1:
            raise ValueError("unexpected session.hpp version, review collector changes")
        text = text.replace(old,new)
    destination.mkdir()
    for folder in ("src","tools"):
        (destination/folder).mkdir()
        for file in (source/folder).iterdir():
            if file.suffix in (".hpp",".cpp",".py"):
                shutil.copyfile(file,destination/folder/file.name)
    for name in ("CMakeLists.txt","build.cmd","start.cmd","symbols.txt","symbols-10.txt","symbols-1000.txt"):
        shutil.copyfile(source/name,destination/name)
    (destination/"src/session.hpp").write_text(text,encoding="utf-8")
    # The copied offline recovery fixture now has one more registered screen.
    fixture = destination/"tools/recovery_test.cpp"
    test = fixture.read_text(encoding="utf-8")
    for old,new in [("screens==45","screens==46"),("screens.size()==45","screens.size()==46"),
                    ("registerCalls==90","registerCalls==92"),("registerCalls==45","registerCalls==46"),
                    ("registerCalls==135","registerCalls==138"),("50000,45","50000,46"),
                    ('src.screens.count(L"9200")','src.screens.count(L"9200") && src.screens.count(L"9201")'),
                    ("OK: 45 screens","OK: 46 screens")]:
        test = test.replace(old,new)
    test = test.replace("    src.send();\n    src.failRead=true;", """    src.time=L"3";
    src.send(L"장시작시간");
    s.poll();
    expect(s.metrics.sequence==0 && content(folder/"operation.csv").find(",3\\n")!=std::string::npos,
           "market status does not consume sequence");
    src.time=L"090001";
    src.send();
    src.failRead=true;""")
    fixture.write_text(test,encoding="utf-8")
    dashboard = destination/"tools/dashboard_test.cpp"
    dashboard.write_text(dashboard.read_text(encoding="utf-8").replace("app.screenCount()==45",
                         "app.screenCount()==46"),encoding="utf-8")


if __name__ == "__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    args=parser.parse_args()
    make_copy(args.source,args.destination)
