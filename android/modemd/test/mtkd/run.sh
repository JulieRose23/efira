#!/bin/sh
# Runs efira-mtkd against a fake logger and modem (fake_logger.c) on any rooted phone. The phone's own modem, /dev and
# services are not touched: the port, sockets and lock belong to the test.   ./run.sh [adb serial]
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
serial="${1:-}"
adb() { command adb ${serial:+-s "$serial"} "$@"; }
ndk="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/* | sort | tail -1)"
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
d=/data/local/tmp/efira-mtkd-test
# Two helper builds: a 5G modem (log first) and a Helio (md_monitor first).
for nr in 1 0; do
  "$bin/aarch64-linux-android29-clang" -O1 -Wall -DNR_MODEM=$nr -DGS_PORT="\"$d/port\"" -DEMD_SOCKET='"efira.test.logger"' -DLOCK_FILE="\"$d/lock\"" \
    -DMDM_SOCKET='"efira.test.monitor"' -o "$out/efira-mtkd$([ $nr = 0 ] && echo -helio || true)" "$here/../../efira-mtkd.c" -ldl
done
"$bin/aarch64-linux-android29-clang" -O1 -Wall -o "$out/fake_monitor" "$here/fake_monitor.c"
"$bin/aarch64-linux-android29-clang" -O1 -Wall -o "$out/fake_logger" "$here/fake_logger.c"
"$bin/aarch64-linux-android29-clang" -O1 -Wall -o "$out/fake_atci" "$here/fake_atci.c"
# A Pixel with a MediaTek modem: AT commands over the RIL's socket.
"$bin/aarch64-linux-android29-clang" -O1 -Wall -DNR_MODEM=1 -DTENSOR=1 -DRIL_ATCI="\"$d/atci\"" -DGS_PORT="\"$d/none\"" -DEMD_SOCKET='"efira.test.none"' \
  -DLOCK_FILE="\"$d/lock\"" -DMDM_SOCKET='"efira.test.nomonitor"' -o "$out/efira-mtkd-tensor" "$here/../../efira-mtkd.c" -ldl
"$bin/aarch64-linux-android29-clang" -O1 -Wall -o "$out/ask" "$here/ask.c"
# An NVRAM read request as the app composes it (MtkNvramProtocol): LID 0xEF1D record 1 tagged 0x5A, and LID 0x0B48.
nvread=02100018000700070004004f1e00001000000000001000000000000000000000000000000000010010005a0000001def000001000100
nvother=02100018000700070004004f1e00001000000000001000000000000000000000000000000000010010005b000000480b000001000100
nvwrite=0210001800070007000400511e00001000000000001000000017000000170000000100000000010010005c0000001def000001000000000000000000001000000000000000000000000000000000
cat > "$out/test.sh" <<EOF
cd $d
clean() { pkill -9 -f '^$d/' ; pkill -9 -f '^./(efira-mtkd|fake_logger|fake_monitor|fake_atci)' ; sleep 0.3; rm -f port port.bak lock md1_mdmlayout.app.txt; echo > port; }
now() { date +%s%3N; }
ask() { ./ask efira_test "\$1" 3; }
wait_for() { i=0; while [ \$i -lt \$3 ]; do ask '{"cmd":"state"}' | grep -q "\$1" && return 0; sleep 0.5; i=\$((i+1)); done; echo "FAILED: \$2"; ask '{"cmd":"state"}'; return 1; }
check() { if eval "\$2"; then echo "ok: \$1"; else echo "FAILED: \$1"; fi; }
helio() { setsid ./efira-mtkd-helio -uid 0 -name efira_test </dev/null >/dev/null 2>>err & }
mtkd() { setsid ./efira-mtkd -uid 0 -name efira_test </dev/null >/dev/null 2>>err & }

echo '== a whole start'; clean; : > err
cat > md1_mdmlayout.bin <<'L'
###### VER 2.0 ######
#GLOBAL_ID
PROTOCOL_SECTION__NR_SIB1(1318)
#MSG_INFO
MSG_ID_EM_IMC_SIP_INFO_IND(17468), direction, 198, 1
MSG_ID_EM_IMC_REG_INFO_IND(17472), em_info, 56, 4
MSG_ID_EM_IMC_REG_INFO_IND(17472), private_uid[0], 85, 1
MSG_ID_EM_IMC_REG_INFO_IND(17472), private_uid[1], 86, 1
MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND(17511), dlSphCodec, 61, 1
MSG_ID_EM_RRM_MEASUREMENT_REPORT_INFO_IND(17143), rr_em_measurement_report_info.nc_arfcn[0], 86, 2
MSG_ID_EM_RRM_MEASUREMENT_REPORT_INFO_IND(17143), rr_em_measurement_report_info.nc_arfcn[1], 88, 2
#SIM2_INFO
753
#PEER_INFO
MSG_PEERSIZE_OFFSET, 28, 4
MSG_ID_EM_IMC_SIP_INFO_IND(17468), PEER_OFFSET, 228
MSG_ID_EM_IMC_DTMF_INFO_IND(17469), PEER_OFFSET, 100
#PEER_INFO_WITHOUT_HEADER
MSG_ID_EM_IMC_SIP_INFO_IND(17468), PEER_OFFSET, 999
L
setsid ./fake_logger efira.test.logger $d/port 1 1 </dev/null >/dev/null 2>log1 &
sleep 0.3; mtkd
sleep 0.3; check 'answers at once' "ask '{\"cmd\":\"version\"}' | grep -q '\"34\"'"
wait_for '"agent":true' 'the agent answers' 20
sleep 2.5; ask '{"cmd":"state"}'
check 'records kept' "ask '{\"cmd\":\"records\",\"codes\":[36865]}' | grep -q '\"c\":36865'"
check 'a record at the end of a half-megabyte frame kept' "ask '{\"cmd\":\"records\",\"codes\":[36867]}' | grep -q '\"c\":36867'"
check 'and the one after a megabyte of another stream' "ask '{\"cmd\":\"records\",\"codes\":[36871]}' | grep -q '\"c\":36871'"
check 'a frame after half a record kept' "ask '{\"cmd\":\"records\",\"codes\":[36904]}' | grep -q '\"c\":36904'"
check 'no frame was taken for a bad one' "ask '{\"cmd\":\"state\"}' | grep -q '\"bad\":0'"
check 'a SIP message passed on' "ask '{\"cmd\":\"recent\",\"since\":0,\"codes\":[17468]}' | grep -q '5349502f322e3020323030'"
check 'the IMS registration passed on' "ask '{\"cmd\":\"recent\",\"since\":0,\"codes\":[17472]}' | grep -q '\"hex\":\"13'"
check 'engineering messages by their numbers' "ask '{\"cmd\":\"records\",\"codes\":[17472]}' | grep -q '\"c\":17472,\"t\":19'"
check 'the channels named for the app, and the SIP message laid out' "grep -q 'NR_SIB1(1318)' md1_mdmlayout.app.txt && grep -q 'SIP_INFO_IND(17468), PEER_OFFSET, 228' md1_mdmlayout.app.txt && ! grep -q '999\|DTMF' md1_mdmlayout.app.txt"
check 'and the speech codec' "grep -q 'dlSphCodec, 61' md1_mdmlayout.app.txt"
check "a call's packets counted by their stream, the signalling's passed over" "r=\\\$(ask '{\"cmd\":\"rtp\"}'); n=\\\$(echo \"\\\$r\" | grep -o '\"n\":[0-9]*' | head -1 | cut -d: -f2); b=\\\$(echo \"\\\$r\" | grep -o '\"bytes\":[0-9]*' | head -1 | cut -d: -f2); seen=\\\$(echo \"\\\$r\" | grep -o '\"seen\":[0-9]*' | cut -d: -f2); [ \"\\\$n\" -gt 1 ] && [ \\\$((n * 61)) = \"\\\$b\" ] && [ \"\\\$seen\" -gt \"\\\$n\" ] && echo \"\\\$r\" | grep -q '\"ssrc\":2490009334,\"pt\":104,\"kind\":3'"
check 'and GSM measurements, an array by its first element' "grep -q 'nc_arfcn\[0\], 86' md1_mdmlayout.app.txt && ! grep -q 'nc_arfcn\[1\]' md1_mdmlayout.app.txt"
check 'of the registration, a string by its first character' "grep -q 'private_uid\[0\], 85' md1_mdmlayout.app.txt && ! grep -q 'private_uid\[1\]' md1_mdmlayout.app.txt"
check 'LTE paging told out of the log' "ask '{\"cmd\":\"ota\",\"since\":0}' | grep -q '\"id\":16777507,\"mod\":664,\"ch\":704,\"pre\":\"14050000ad01\",\"hex\":\"400123456789\"'"
check 'NR release too' "ask '{\"cmd\":\"ota\",\"since\":0}' | grep -q '\"mod\":911,\"ch\":1301,\"pre\":\"0eb00500f800\",\"hex\":\"1004\"'"
ask '{"cmd":"diag","since":0}' >/dev/null; sleep 2.5
check 'the raw stream: the records' "ask '{\"cmd\":\"diag\",\"since\":0}' | head -c 300 | grep -aq '\"level\":1,.*\"bytes\":[1-9]'"
ask '{"cmd":"diag","since":0,"all":true}' >/dev/null; sleep 2.5
check 'and every byte' "ask '{\"cmd\":\"diag\",\"since\":0,\"all\":true}' | head -c 300 | grep -aq '\"level\":2,.*\"bytes\":[1-9]'"
check 'and off again' "ask '{\"cmd\":\"diag\",\"on\":false}' | grep -q '\"level\":0'"
check 'an NVRAM record read through the modem' "ask '{\"cmd\":\"nvram\",\"dhl\":14,\"hex\":\"$nvread\",\"cnf\":7760,\"module\":7,\"access\":90,\"modfilter\":41,\"sapfilter\":42,\"sap\":4}' | grep -q '\"ok\":true,\"hex\":\"15.*0000000000000800000000000000000000000000000000\"'"
check 'the NVRAM module let into the log once, before it' "grep -c 'dhl 41' log1 | grep -qx 1 && grep -c 'dhl 42' log1 | grep -qx 1 && grep -q 'dhl 14' log1"
check 'a refused read comes back with its code' "ask '{\"cmd\":\"nvram\",\"dhl\":14,\"hex\":\"$nvother\",\"cnf\":7760,\"module\":7,\"access\":91,\"modfilter\":41,\"sapfilter\":42,\"sap\":4}' | grep -q '\"ok\":true,\"hex\":\"15'"
check 'no confirm in 6 s said so' "./ask efira_test '{\"cmd\":\"nvram\",\"dhl\":14,\"hex\":\"$nvread\",\"cnf\":7762,\"module\":7,\"access\":92}' 9 | grep -q 'no answer from the modem'"
check 'an NVRAM record written through the modem' "ask '{\"cmd\":\"nvram\",\"dhl\":14,\"hex\":\"$nvwrite\",\"cnf\":7762,\"module\":7,\"access\":92}' | grep -q '\"ok\":true,\"hex\":\"15.*521e.*5c0000001def000001000000\"'"
check 'and read back as written' "ask '{\"cmd\":\"nvram\",\"dhl\":14,\"hex\":\"$nvread\",\"cnf\":7760,\"module\":7,\"access\":90}' | grep -q '\"ok\":true,\"hex\":\"15.*0000000000001000000000000000000000000000000000\"'"
check 'the fake modem kept the write' "grep -q 'nvram write ef1d.1 23 bytes: kept' log1"
# A request longer than the helper's line (160 KB) is refused whole, not cut short and carried out.
check 'a request too long refused whole' "{ printf '{\"cmd\":\"nvram\",\"dhl\":14,\"cnf\":7762,\"module\":7,\"access\":93,\"hex\":\"$nvwrite'; printf '%0170000d' 0; printf '\"}'; } | ./ask efira_test - 9 | grep -q 'request too long' && grep -c 'nvram write' log1 | grep -qx 1"
a=\$(now); pkill -TERM -f '^./efira-mtkd'; while pgrep -f '^./efira-mtkd' >/dev/null; do sleep 0.1; done; b=\$(now)
echo "left in \$((b-a)) ms"; check 'the port is back' '[ -f port ] && [ ! -L port ] && [ ! -e port.bak ]'

echo '== told to leave while the logger is slow to start, the next one right after'; clean; : > err
setsid ./fake_logger efira.test.logger $d/port 25 1 </dev/null >/dev/null 2>log2 &
sleep 0.3; mtkd
sleep 4; pkill -TERM -f '^./efira-mtkd'; a=\$(now); mtkd
i=0; while [ \$i -lt 80 ]; do ask '{"cmd":"version"}' 2>/dev/null | grep -q '"34"' && break; sleep 0.25; i=\$((i+1)); done; b=\$(now)
echo "the next answers after \$((b-a)) ms"; check 'within 3 s' "[ \$((b-a)) -lt 3000 ]"
wait_for '"agent":true' 'the agent answers the second helper' 140
ask '{"cmd":"state"}'; cat err

echo '== a mute logger: told to leave'; clean; : > err
setsid ./fake_logger efira.test.logger $d/port 1 0 </dev/null >/dev/null 2>log3 &
sleep 0.3; mtkd
sleep 2; a=\$(now); pkill -TERM -f '^./efira-mtkd'; while pgrep -f '^./efira-mtkd' >/dev/null; do sleep 0.1; done; b=\$(now)
echo "left in \$((b-a)) ms"; check 'within 8 s' "[ \$((b-a)) -lt 8000 ]"; check 'the port is back' '[ -f port ] && [ ! -L port ] && [ ! -e port.bak ]'

echo '== killed, the next one starts from what it left'; clean; : > err
setsid ./fake_logger efira.test.logger $d/port 1 1 </dev/null >/dev/null 2>log4 &
sleep 0.3; mtkd; wait_for '"agent":true' 'the agent answers' 20
pkill -KILL -f '^./efira-mtkd'; sleep 0.3; mtkd; sleep 0.5; wait_for '"agent":true' 'the agent answers again' 60
clean

echo '== Helio: md_monitor first'; : > err
cat > md1_mdmlayout.bin <<'L'
###### VER 2.0 ######
#OTA_INFO
ERRC_RRC_SIB1(16777507), OTA_MSG_OFFSET, 12
#MSG_INFO
MSG_ID_EM_EL1_STATUS_IND(16370), em_info, 24, 4
#GLOBAL_ID
PROTOCOL_SECTION__LTE_RRC_BCCH_DL_SCH(701)
#SIM2_INFO
753
L
setsid ./fake_monitor efira.test.monitor </dev/null >/dev/null 2>log5 &
sleep 0.3; helio; wait_for '"mode":"monitor"' 'md_monitor taken' 20; sleep 2
ask '{"cmd":"state"}'
check 'read by the layout, no agent' "ask '{\"cmd\":\"state\"}' | grep -q '\"classic\":true.*\"agent\":false'"
check 'engineering messages' "ask '{\"cmd\":\"em\",\"ids\":[16370]}' | grep -q '\"m\":16370,\"mod\":753'"
ask '{"cmd":"diag","since":0}' >/dev/null; sleep 2
check 'the raw stream: the traps' "ask '{\"cmd\":\"diag\",\"since\":0}' | head -c 300 | grep -aq '\"level\":1,.*\"bytes\":[1-9]'"
check 'signalling by the trace' "ask '{\"cmd\":\"ota\",\"since\":0}' | grep -q '\"id\":16777507,\"mod\":664,\"ch\":0,\"pre\":\"\",\"hex\":\"6000aabb\"'"
check 'the extract for the app' 'grep -q EL1_STATUS md1_mdmlayout.app.txt'
check 'the port untouched' '[ -f port ] && [ ! -L port ]'
a=\$(now); pkill -TERM -f '^./efira-mtkd-helio'; while pgrep -f '^./efira-mtkd-helio' >/dev/null; do sleep 0.1; done; b=\$(now)
echo "left in \$((b-a)) ms"; check 'the session closed' 'grep -q Session.close log5 && grep -q Trap.disable log5'

echo '== Helio without md_monitor: the classic trace'; clean
setsid ./fake_logger efira.test.logger $d/port 1 1 1 classic </dev/null >/dev/null 2>log6 &
sleep 0.3; a=\$(now); helio; wait_for '"classic":true' 'the classic trace' 60; b=\$(now)
echo "read after \$((b-a)) ms"; check 'the answers without an ending are not waited out' "[ \$((b-a)) -lt 15000 ]"; sleep 2
ask '{"cmd":"state"}'
check 'signalling by the trace' "ask '{\"cmd\":\"ota\",\"since\":0}' | grep -q '\"id\":16777507,\"mod\":664,\"ch\":0,\"pre\":\"\",\"hex\":\"6000aabb\"'"
ask '{"cmd":"diag","since":0}' >/dev/null; sleep 2.5
check 'the raw stream: what the trace was found to hold' "ask '{\"cmd\":\"diag\",\"since\":0}' | head -c 300 | grep -aq '\"level\":1,.*\"bytes\":[1-9]'"
a=\$(now); pkill -TERM -f '^./efira-mtkd-helio'; while pgrep -f '^./efira-mtkd-helio' >/dev/null; do sleep 0.1; done; b=\$(now)
echo "left in \$((b-a)) ms"; check 'within 3 s' "[ \$((b-a)) -lt 3000 ]"; check 'the port is back' '[ -f port ] && [ ! -L port ] && [ ! -e port.bak ]'

echo '== a Pixel with a MediaTek modem: AT through the RIL'; clean
setsid ./fake_atci $d/atci </dev/null >/dev/null 2>log7 &
sleep 0.3; setsid ./efira-mtkd-tensor -uid 0 -name efira_test </dev/null >/dev/null 2>>err &
sleep 0.5; check 'the socket is the channel, of the first SIM' "ask '{\"cmd\":\"version\"}' | grep -q '\"at\":\"[^\"]*atci\",\"atsim\":\"\"'"
check 'LTE masks' "ask '{\"cmd\":\"at\",\"line\":\"AT+EPBSE?\"}' | grep -q '\"reply\":\"+EPBSE: 154,147,524511,160,66,0,0,0,0,0\",\"final\":\"OK\"'"
check 'a result with no line end after it' "ask '{\"cmd\":\"at\",\"line\":\"AT+EPBSEH=?\"}' | grep -q '1B.*\"final\":\"OK\"'"
check 'an NR mask set (longer than 127 bytes)' "ask '{\"cmd\":\"at\",\"line\":\"AT+EPBSEH=\\\\\"0000009A\\\\\",\\\\\"00000093\\\\\",\\\\\"0008006F0000000000000002\\\\\",\\\\\"000000000000000000003000000000000000000000000000000000000000000000000001\\\\\"\"}' | grep -q '\"final\":\"OK\"'"
check 'and read back' "ask '{\"cmd\":\"at\",\"line\":\"AT+EPBSEH?\"}' | grep -q '000000000000000000003000000000000000000000000000000000000000000000000001.\{1,4\}\",\"final\":\"OK\"'"
check 'a refusal in its own words' "ask '{\"cmd\":\"at\",\"line\":\"AT+EMMCHLCK=?\"}' | grep -q '\"final\":\"+CME ERROR: 100\"'"
wait_for '"started":true' 'the start is over' 40
check 'no log on this phone, said so' "ask '{\"cmd\":\"state\"}' | grep -q '\"mode\":\"none\"'"
cat log7
clean; rm -rf $d
EOF
adb shell "rm -rf $d; mkdir -p $d"
adb push -q "$out/efira-mtkd" "$out/efira-mtkd-helio" "$out/efira-mtkd-tensor" "$out/fake_logger" "$out/fake_monitor" "$out/fake_atci" "$out/ask" "$out/test.sh" "$d/"
adb shell "chmod 755 $d/*; su -c 'sh $d/test.sh'"
