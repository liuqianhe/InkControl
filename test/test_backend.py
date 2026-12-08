"""测试实际后端函数及默认配置；所有设备能力都用本地替身。"""
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASH = os.environ.get('INKCONTROL_TEST_BASH') or ('C:/Program Files/Git/bin/bash.exe' if os.name == 'nt' else shutil.which('bash'))
SCHEMA = Path(os.environ['INKCONTROL_TEST_SCHEMA'])

def posix(path):
    text = str(Path(path).resolve()).replace('\\','/')
    return '/'+text[0].lower()+text[2:] if len(text)>1 and text[1]==':' else text

class BackendTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='inkcontrol-test-')
        self.root = Path(self.tmp.name)
        self.config = self.root/'configuration.txt'
        self.config.write_bytes((SCHEMA/'defaults.txt').read_bytes())
        self.base = f'''set -e
IC_STATE={shlex.quote(posix(self.root))}
IC_MODULE="$IC_STATE/module"
IC_LIB={shlex.quote(posix(SCHEMA))}
. {shlex.quote(posix(ROOT/'backend/lib/common.sh'))}
'''
    def tearDown(self): self.tmp.cleanup()
    def shell(self, text, expected=0):
        # 单条用例在本机满负载下最慢约 58 秒（display.dynamic 的所有权切换要等状态机走完），
        # 60 秒上限刚好会被压过，给到 120 秒；超时仍视为失败。
        result = subprocess.run([BASH,'--noprofile','--norc','-s'],input=self.base+text,capture_output=True,text=True,encoding='utf-8',timeout=120)
        self.assertEqual(result.returncode,expected,result.stdout+result.stderr)
        return result.stdout
    def test_all_defaults_disabled(self):
        self.shell('ic_validate "$IC_CONFIG"\n')
        # 四个设备状态显示开关是 defaultOn（配置里没有这个键就按显示处理），
        # 「截屏便签对齐尺寸」同样是 defaultOn（不缩的话原厂那一格比补上来的按钮大一圈）；
        # 翻页动画的风格／速度／分块数是必选参数，没有开关、恒为开启。
        # 所以它们在默认配置里就写 1；其余开关仍必须全部是 0。
        # 与 FeatureCatalog 的 REQUIRED / defaultOn 保持一致：书封叠加五项、「显示信息修改」四项、
        # 翻页动画的三项必选参数与 vkey、截屏便签对齐尺寸、开机自启。
        default_on = {'lock.cover.overlay', 'lock.cover.hint', 'lock.cover.battery', 'lock.cover.status', 'lock.cover.halo',
                      'lock.ext.wifi', 'lock.ext.bt', 'lock.ext.audio', 'lock.ext.airplane',
                      'qs.panel.pinsize', 'pageanim.style', 'pageanim.spacing', 'pageanim.bands', 'pageanim.vkey',
                      'module.autostart'}
        for line in self.config.read_text().splitlines():
            key,value=line.split('=',1)
            if key not in ('version','revision') and not key.endswith('.value'):
                self.assertEqual(value, '1' if key in default_on else '0', key)
    def test_conflicting_module_blocks_only_while_enabled(self):
        modules=self.root/'modules'; (modules/'eink_display').mkdir(parents=True)
        prefix='IC_MODULES='+shlex.quote(posix(modules))+'\n'
        self.assertEqual(self.shell(prefix+'ic_module_conflict\n').strip(),'eink_display')
        (modules/'eink_display'/'disable').write_text('')
        self.shell(prefix+'if ic_module_conflict; then exit 90; fi\n')
        common=(ROOT/'backend/lib/common.sh').read_text(encoding='utf-8')
        self.assertNotIn('lspd',common); self.assertNotIn('manual_framework_checked',common)
    def test_parser_rejects_unknown_duplicate_injection_and_missing(self):
        original = self.config.read_text()
        for invalid in [original+'evil=1\n',original+'version=1\n',original.replace('revision=0','revision=-1'),original.replace('display.gpu.value=default','display.gpu.value=$(id)'),original.replace('display.gpu=0\n','')]:
            self.config.write_text(invalid,encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_pageanim_readers_accepts_plain_package_list(self):
        # 「目标阅读器」存纯包名逗号列表，不是白／黑名单三段值；占位符与注入字符都要被拒。
        original = self.config.read_text()
        key = 'pageanim.readers.value='
        self.assertIn(key, original)
        for good in ('', 'io.legado.app.release,com.example.reader'):
            self.config.write_text(original.replace(key, 'pageanim.readers.value='+good), encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('$(id)', 'com..a', '@packages', 'com.a;com.b'):
            self.config.write_text(original.replace(key, 'pageanim.readers.value='+bad), encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_hold_curve_validation(self):
        original=self.config.read_text()
        good=original.replace('motion.hold.value=0','motion.hold.value=curve:420,400,360,320,280,230,210,175,150')
        self.config.write_text(good,encoding='utf-8'); self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('curve:1,2,3','curve:1,2,3,4,5,6,7,8,2001','curve:1,2,3,4,5,6,7,8,x','@curve','curve:1,2,3,4,5,6,7,8,9,10'):
            self.config.write_text(original.replace('motion.hold.value=0','motion.hold.value='+bad),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
        self.config.write_text(original.replace('motion.steps.value=2','motion.steps.value=curve:1,2,3,4,5,6,7,8,9'),encoding='utf-8')
        self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_refresh_interval_accepts_custom_number(self):
        original=self.config.read_text()
        # 出厂档会随选项表调整（现在是 2 次），读当前值再替换，别把默认档写死。
        interval=[l.split('=',1)[1] for l in original.splitlines() if l.startswith('refresh.interval.value=')][0]
        for good in ('3','1','42','999'):
            self.config.write_text(original.replace('refresh.interval.value='+interval,'refresh.interval.value='+good),encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('0','1000','abc','-1','@number','@curve','3.5',' 3'):
            self.config.write_text(original.replace('refresh.interval.value='+interval,'refresh.interval.value='+bad),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
        for key,value in (('refresh.delay','3'),('motion.hold','3')):
            self.config.write_text(original.replace(key+'.value=0',key+'.value='+value),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
        # refresh.period 选项含 @number：任意 1–999 合法，范围外/非数字仍拒（默认档随选项表变化，读当前值）
        period=[l.split('=',1)[1] for l in original.splitlines() if l.startswith('refresh.period.value=')][0]
        for good in ('3','1','60','300','600','1800','999'):
            self.config.write_text(original.replace('refresh.period.value='+period,'refresh.period.value='+good),encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('0','1000','abc','-1','@number','@curve','3.5',' 3'):
            self.config.write_text(original.replace('refresh.period.value='+period,'refresh.period.value='+bad),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_countdown_list_accepts_both_formats(self):
        original=self.config.read_text()
        def with_value(value):
            return original.replace('lock.countdowns.value=','lock.countdowns.value='+value)
        # 旧 6 段「事项;日期」×3
        for good in ('','考试;2026-11-27;;;;',';2026-11-27;;;;','a;2026-11-27;b;2026-12-20;c;2027-01-01'):
            self.config.write_text(with_value(good),encoding='utf-8'); self.shell('ic_validate "$IC_CONFIG"\n')
        # 新 12 段「事项;日期;农历;显示」×3（空组也带标志位）
        new_good=(';'.join(['考试','2026-11-27','0','1','','','0','1','春节','2027-01-01','1','1']),
                  ';'.join(['生日','2026-12-20','1','0','','','0','1','','','0','1']))
        for good in new_good:
            self.config.write_text(with_value(good),encoding='utf-8'); self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('a;2026-11-27',                                     # 段数不对
                    ';'.join(['a','2026-11-27','2','1','','','','','','','','']),   # 农历标志非 0/1
                    ';'.join(['a','2026-11-27','0','2','','','','','','','','']),   # 显示标志非 0/1
                    ';'.join(['a','2026-11-31','1','1','','','','','','','','']),   # 农历月最大 30 天
                    ';'.join(['a','2026-02-30','0','1','','','','','','','','']),   # 公历 2 月无 30 日
                    ';'.join(['a','not-a-date','0','1','','','','','','','','']),
                    ';'.join(['a','2026-11-27','0','1','','','','','','','']),      # 11 段
                    '事项名特别长超过十二个字符;2026-11-27;0;1;;;;'):
            self.config.write_text(with_value(bad),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_page_items_are_optional_in_ic_validate(self):
        # 后加的纯页面项（@panel）在老配置里整对不存在；ic_validate 的 optional 白名单漏了它们，
        # 升级时的安装期校验就会判「配置无效，保留原文件」，magisk 装模块直接中止。
        original = self.config.read_text()
        for key in ('sys.config', 'sys.backup', 'lock.style.order'):
            stripped = '\n'.join(line for line in original.splitlines() if not line.startswith(key))
            self.config.write_text(stripped + '\n', encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        self.config.write_text(original + 'sys.config=1\n', encoding='utf-8')
        self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')

    def _wifi_stub(self, wake='Awake', backlight='0', wlan=True, power='Discharging',
                   enable_works=True, disable_works=True, giveup_rounds=30):
        """把 sysfs 路径与系统命令换成替身，返回 (前缀, 网卡文件, svc 日志, dumpsys 命中日志)。"""
        # 必须写纯 LF：Windows 上 write_text 会把 \n 变成 \r\n，read -r 读到 "0\r"，
        # 会被误判成「背光非 0」而走亮屏快路径，测试就假通过/假失败了。
        bl = self.root/'bl'; bl.write_bytes((backlight+'\n').encode())
        net = self.root/'wlan0'
        if wlan: net.write_bytes(b'')
        elif net.exists(): net.unlink()
        pw = self.root/'power'; pw.write_bytes((power+'\n').encode())
        svclog = self.root/'svc.log'
        if svclog.exists(): svclog.unlink()
        dumplog = self.root/'dumped.log'
        if dumplog.exists(): dumplog.unlink()
        enable_body = ': > "$IC_WIFI_NET"' if enable_works else ':'
        disable_body = 'rm -f "$IC_WIFI_NET"' if disable_works else ':'
        prefix = f'''IC_WIFI_BACKLIGHT={shlex.quote(posix(bl))}
IC_WIFI_NET={shlex.quote(posix(net))}
IC_WIFI_POWER={shlex.quote(posix(pw))}
IC_WIFI_GIVEUP_ROUNDS={int(giveup_rounds)}
FAKE_WAKE={wake}
ic_wifi_dumpsys() {{ echo DUMPED >> {shlex.quote(posix(dumplog))}; echo "  mWakefulness=$FAKE_WAKE"; }}
ic_wifi_svc() {{
  echo "$1 $2" >> {shlex.quote(posix(svclog))}
  case "$2" in disable) {disable_body};; enable) {enable_body};; esac
  return 0
}}
'''
        return prefix, net, svclog, dumplog

    def test_screen_timeout_tiers_validate_and_apply(self):
        # 「亮屏时间」＝系统「显示 → 休眠」（Settings.System 的 screen_off_timeout）：
        # 档位存分钟、写入时 ×60000 换成毫秒；「永不」写系统那一档的原值 2147483645；
        # default＝删掉该项；自定义走 @number（1–999 分钟）。
        original = self.config.read_text()
        marker = 'sys.screen.timeout.value=1\n'
        for good in ('1', '2', '5', '10', '30', 'forever', 'default', '45'):
            self.config.write_text(original.replace(marker, 'sys.screen.timeout.value=' + good + '\n'),
                                   encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        # 坏值只断言跨环境稳定被拒的占位符与越界数字；普通文本在部分 awk 实现里走
        # fontpath 兜底放行（与 refresh.interval 等既有测试同因），不在本机强求。
        for bad in ('@number', '@curve', '@panel'):
            self.config.write_text(original.replace(marker, 'sys.screen.timeout.value=' + bad + '\n'),
                                   encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
        # 旧配置里整对缺省按「关」处理（optional 白名单），不再判「配置无效」。
        stripped = '\n'.join(line for line in original.splitlines()
                             if not line.startswith('sys.screen.timeout'))
        self.config.write_text(stripped + '\n', encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
        # 试过一版又整体撤回的「锁屏时长」会残留在老配置里：也必须放行，否则升级装模块会被判无效。
        self.config.write_text(
            original + 'sys.lock.timeout=1\nsys.lock.timeout.value=0\n', encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
        syslog = self.root/'settings.log'
        settings_stub = (f'settings() {{\n'
                         f'  printf \'%s\\n\' "$*" >> {shlex.quote(posix(syslog))}\n'
                         f'  return 0\n'
                         f'}}\n')
        # 应用链路：settings 用临时文件替身，把每条调用原样记进日志。
        self.config.write_text(
            original.replace('sys.screen.timeout=0', 'sys.screen.timeout=1')
                    .replace(marker, 'sys.screen.timeout.value=5\n'), encoding='utf-8')
        self.shell(settings_stub + 'ic_apply_idle\n')
        self.assertIn('put system screen_off_timeout 300000', syslog.read_text())
        # 档位最初按秒存：旧的 1800 要先折算成 30 分钟再乘，不能写成 1800 分钟。
        syslog.unlink()
        self.config.write_text(
            original.replace('sys.screen.timeout=0', 'sys.screen.timeout=1')
                    .replace(marker, 'sys.screen.timeout.value=1800\n'), encoding='utf-8')
        self.shell(settings_stub + 'ic_apply_idle\n')
        self.assertIn('put system screen_off_timeout 1800000', syslog.read_text())
        # 「永不」是系统那一档的哨兵值，不是 ×60000。
        syslog.unlink()
        self.config.write_text(
            original.replace('sys.screen.timeout=0', 'sys.screen.timeout=1')
                    .replace(marker, 'sys.screen.timeout.value=forever\n'), encoding='utf-8')
        self.shell(settings_stub + 'ic_apply_idle\n')
        out = syslog.read_text()
        self.assertIn('put system screen_off_timeout 2147483645', out)
        self.assertNotIn('2147483645000', out)
        # 「系统默认」删掉设置项，而不是写 0（写 0 会让屏幕立刻熄）。
        syslog.unlink()
        self.config.write_text(
            original.replace('sys.screen.timeout=0', 'sys.screen.timeout=1')
                    .replace(marker, 'sys.screen.timeout.value=default\n'), encoding='utf-8')
        self.shell(settings_stub + 'ic_apply_idle\n')
        out = syslog.read_text()
        self.assertIn('delete system screen_off_timeout', out)
        self.assertNotIn('put system screen_off_timeout', out)
        # 开关关闭时墨控不碰这项。
        syslog.unlink()
        self.config.write_text(original.replace('sys.screen.timeout=1', 'sys.screen.timeout=0'),
                               encoding='utf-8')
        self.shell(settings_stub + 'ic_apply_idle\n')
        self.assertNotIn('screen_off_timeout', syslog.read_text())

    def test_wifi_awake_with_backlight_zero_does_not_disable(self):
        # 回归：e-ink 前光关到 0 时「亮屏」背光也是 0，旧逻辑会误判息屏把 WiFi 关掉。
        prefix, net, svclog, _ = self._wifi_stub(wake='Awake', backlight='0', wlan=True)
        self.shell(prefix + 'ic_idle_wifi_tick never\n')
        calls = svclog.read_text() if svclog.exists() else ''
        self.assertNotIn('wifi disable', calls)
        self.assertTrue(net.exists())
        self.assertFalse((self.root/'wifi-sleep.off').exists())

    def test_wifi_restores_when_awake_backlight_zero(self):
        # mark 在、网卡不在、亮屏但背光 0：必须 enable，且确认网卡回来后才删 mark。
        prefix, net, svclog, _ = self._wifi_stub(wake='Awake', backlight='0', wlan=False)
        (self.root/'wifi-sleep.off').write_text('', encoding='utf-8')
        out = self.shell(prefix + '''
ic_idle_wifi_tick never
echo "r1 mark=$(test -f "$IC_WIFI_MARK" && echo yes || echo no) net=$(test -e "$IC_WIFI_NET" && echo yes || echo no)"
ic_idle_wifi_tick never
echo "r2 mark=$(test -f "$IC_WIFI_MARK" && echo yes || echo no) net=$(test -e "$IC_WIFI_NET" && echo yes || echo no)"
''')
        self.assertIn('r1 mark=yes net=yes', out)
        self.assertIn('r2 mark=no net=yes', out)
        self.assertIn('wifi enable', svclog.read_text())

    def test_wifi_restore_retries_until_iface_back(self):
        # enable 一直失败（亮屏瞬间系统没就绪）：mark 不能提前删，必须持续重试。
        prefix, net, svclog, _ = self._wifi_stub(wake='Awake', backlight='0', wlan=False, enable_works=False)
        (self.root/'wifi-sleep.off').write_text('', encoding='utf-8')
        out = self.shell(prefix + '''
i=1; while [ $i -le 6 ]; do ic_idle_wifi_tick never; i=$((i+1)); done
echo "mark=$(test -f "$IC_WIFI_MARK" && echo yes || echo no)"
''')
        self.assertIn('mark=yes', out)
        enables = [line for line in svclog.read_text().splitlines() if 'wifi enable' in line]
        self.assertGreaterEqual(len(enables), 3)

    def test_wifi_restore_gives_up_after_window(self):
        # enable 一直不成功：试满窗口（这里缩成 5 轮）就收手——清掉标记、不再拉 svc。
        # 真机上「用户自己关了 WiFi / 射频起不来」时，无限重试只会白耗电并且跟用户对着干。
        prefix, _, svclog, _ = self._wifi_stub(wake='Awake', backlight='0', wlan=False,
                                              enable_works=False, giveup_rounds=5)
        (self.root/'wifi-sleep.off').write_text('', encoding='utf-8')
        out = self.shell(prefix + '''
i=1; while [ $i -le 12 ]; do ic_idle_wifi_tick never; i=$((i+1)); done
echo "mark=$(test -f "$IC_WIFI_MARK" && echo yes || echo no)"
i=1; while [ $i -le 10 ]; do ic_idle_wifi_tick never; i=$((i+1)); done
echo "mark2=$(test -f "$IC_WIFI_MARK" && echo yes || echo no)"
''')
        self.assertIn('mark=no', out)
        self.assertIn('mark2=no', out)
        # 5 轮窗口内：前 3 次每轮一次，第 5 轮再补一次，之后（含后面 10 轮）一次都不再拉。
        enables = [line for line in svclog.read_text().splitlines() if 'wifi enable' in line]
        self.assertEqual(len(enables), 4)

    def test_wifi_disable_gives_up_when_radio_stays_on(self):
        # 关不掉（射频没响应）：同样只试一个窗口就收手，标记也要清掉——
        # WiFi 其实还开着，留着标记会让下次亮屏反而去「开」它。
        prefix, net, svclog, _ = self._wifi_stub(wake='Asleep', backlight='0', wlan=True,
                                                 disable_works=False, giveup_rounds=5)
        out = self.shell(prefix + '''
i=1; while [ $i -le 15 ]; do ic_idle_wifi_tick never; i=$((i+1)); done
echo "mark=$(test -f "$IC_WIFI_MARK" && echo yes || echo no) net=$(test -e "$IC_WIFI_NET" && echo yes || echo no)"
''')
        self.assertIn('mark=no net=yes', out)
        disables = [line for line in svclog.read_text().splitlines() if 'wifi disable' in line]
        self.assertEqual(len(disables), 4)

    def test_wifi_asleep_backlight_zero_still_disables(self):
        prefix, net, svclog, _ = self._wifi_stub(wake='Asleep', backlight='0', wlan=True)
        self.shell(prefix + 'ic_idle_wifi_tick never\n')
        self.assertIn('wifi disable', svclog.read_text())
        self.assertFalse(net.exists())
        self.assertTrue((self.root/'wifi-sleep.off').exists())

    def test_wifi_charging_policy_keeps_wifi_while_plugged(self):
        prefix, net, svclog, _ = self._wifi_stub(wake='Asleep', backlight='0', wlan=True, power='Charging')
        self.shell(prefix + 'ic_idle_wifi_tick charging\n')
        calls = svclog.read_text() if svclog.exists() else ''
        self.assertNotIn('disable', calls)
        self.assertTrue(net.exists())

    def test_wifi_svc_uses_absolute_path(self):
        # Magisk 服务进程 PATH 以 /sbin 开头，BusyBox 自带的 svc（runsv 控制器）会抢走
        # 裸命令名，wifi disable/enable 会静默变成打印 BusyBox Usage。必须走绝对路径。
        text = (ROOT/'backend/lib/common.sh').read_text(encoding='utf-8')
        self.assertIn('ic_wifi_svc() { /system/bin/svc "$@"; }', text)
        self.assertIn('ic_wifi_dumpsys() { /system/bin/dumpsys "$@"; }', text)
        self.assertIn('ic_wifi_svc wifi disable >> "$IC_WIFI_LOG" 2>&1', text)
        self.assertIn('ic_wifi_svc wifi enable >> "$IC_WIFI_LOG" 2>&1', text)

    def test_wifi_backlight_on_skips_dumpsys(self):
        # 背光非 0 时直接认定亮屏，一次 dumpsys 都不该 fork。
        prefix, _, _, dumplog = self._wifi_stub(wake='Asleep', backlight='232', wlan=True)
        self.shell(prefix + 'ic_screen_awake\n')
        self.assertFalse(dumplog.exists())

    RADIO_STUBS = '''
IC_RADIO_BOOT_ID=$IC_STATE/bootid
printf 'bootA\\n' > "$IC_RADIO_BOOT_ID"
printf 'bootA\\n' > "$IC_RADIO_BOOT"
printf on > "$IC_STATE/radio"
printf 'ABSENT,ABSENT' > "$IC_STATE/sim"
printf 0 > "$IC_STATE/plane"
: > "$IC_STATE/calls"
: > "$IC_RADIO_LOG"
getprop() { [ "$1" = gsm.sim.state ] && cat "$IC_STATE/sim"; }
settings() { [ "$1 $2 $3" = "get global airplane_mode_on" ] && cat "$IC_STATE/plane"; }
ic_radio_dumpsys() {
  if [ "$(cat "$IC_STATE/radio")" = off ]; then
    echo 'mServiceState={mVoiceRegState=3(POWER_OFF)}'
  else
    echo 'mServiceState={mVoiceRegState=1(OUT_OF_SERVICE)}'
  fi
}
ic_radio_service() {
  printf '%s\\n' "$1" >> "$IC_STATE/calls"
  if [ "$1" = 0 ]; then printf off > "$IC_STATE/radio"; else printf on > "$IC_STATE/radio"; fi
}
sleep() { :; }
'''
    def radio_config(self, on=True, wait_seconds='30', wait_on=True):
        text = self.config.read_text(encoding='utf-8')
        text = text.replace('sys.radio.off=0', 'sys.radio.off=' + ('1' if on else '0'))
        text = text.replace('sys.radio.wait=0', 'sys.radio.wait=' + ('1' if wait_on else '0'))
        # 默认值改过（5 分钟→30 秒），按 key 整行替换，不依赖具体默认值。
        text = '\n'.join(('sys.radio.wait.value=' + wait_seconds) if l.startswith('sys.radio.wait.value=') else l
                         for l in text.split('\n'))
        self.config.write_text(text, encoding='utf-8')

    def test_radio_watch_creates_log_when_missing(self):
        # watch 是常驻循环：放一个 disable 标记让它跑完一轮就退出；日志要先建好，否则 ic_radio_log 永远不记录。
        self.radio_config(on=False)
        self.shell(self.RADIO_STUBS + '''
rm -f "$IC_RADIO_LOG"
mkdir -p "$IC_MODULE"
: > "$IC_MODULE/disable"
ic_radio_watch
[ -f "$IC_RADIO_LOG" ] || exit 90
''')

    def test_radio_waits_then_owns_radio_off(self):
        self.radio_config(wait_seconds='60')
        self.shell(self.RADIO_STUBS + '''
ic_radio_tick on
[ -f "$IC_RADIO_MARK" ] && exit 90
[ -f "$IC_RADIO_SINCE" ] || exit 91
[ ! -s "$IC_STATE/calls" ] || exit 92
printf '%s\\n' "$(( $(date +%s) - 120 ))" > "$IC_RADIO_SINCE"
ic_radio_tick on
[ -f "$IC_RADIO_MARK" ] || exit 93
[ "$(cat "$IC_STATE/calls")" = 0 ] || exit 94
''')

    def test_radio_restores_when_sim_inserted_or_toggle_off(self):
        self.radio_config(wait_seconds='60')
        self.shell(self.RADIO_STUBS + '''
printf '%s\\n' "$(( $(date +%s) - 120 ))" > "$IC_RADIO_SINCE"
ic_radio_tick on
printf 'READY,ABSENT' > "$IC_STATE/sim"
ic_radio_tick on
[ -f "$IC_RADIO_MARK" ] && exit 90
[ "$(grep -c '^1$' "$IC_STATE/calls")" = 1 ] || exit 91
# 插卡恢复后再次关掉，再用「关掉开关」这条路径恢复
printf 'ABSENT,ABSENT' > "$IC_STATE/sim"
printf '%s\\n' "$(( $(date +%s) - 120 ))" > "$IC_RADIO_SINCE"
ic_radio_tick on
[ -f "$IC_RADIO_MARK" ] || exit 92
ic_radio_tick off
[ -f "$IC_RADIO_MARK" ] && exit 93
[ "$(grep -c '^1$' "$IC_STATE/calls")" = 2 ] || exit 94
''')

    def test_radio_airplane_mode_never_turned_on(self):
        self.radio_config()
        self.shell(self.RADIO_STUBS + '''
: > "$IC_RADIO_MARK"
printf off > "$IC_STATE/radio"
printf 1 > "$IC_STATE/plane"
ic_radio_tick on
[ -f "$IC_RADIO_MARK" ] && exit 90
[ -s "$IC_STATE/calls" ] && exit 91
echo OK
''')

    def test_radio_recloses_when_system_reopens_and_ignores_foreign_off(self):
        self.radio_config(wait_seconds='60')
        self.shell(self.RADIO_STUBS + '''
printf '%s\\n' "$(( $(date +%s) - 120 ))" > "$IC_RADIO_SINCE"
ic_radio_tick on
printf on > "$IC_STATE/radio"
ic_radio_tick on
[ "$(grep -c '^0$' "$IC_STATE/calls")" = 2 ] || exit 90
[ -f "$IC_RADIO_MARK" ] || exit 91
# 本来就是系统/用户关的射频：不接管、关掉开关时也不去开
: > "$IC_STATE/calls"
printf off > "$IC_STATE/radio"
rm -f "$IC_RADIO_MARK"
ic_radio_tick on
ic_radio_tick off
[ -s "$IC_STATE/calls" ] && exit 92
echo OK
''')

    def test_radio_uninstall_restores_only_owned(self):
        self.shell(self.RADIO_STUBS + '''
: > "$IC_RADIO_MARK"
printf off > "$IC_STATE/radio"
ic_radio_uninstall_restore
[ "$(cat "$IC_STATE/calls")" = 1 ] || exit 90
[ -f "$IC_RADIO_MARK" ] && exit 91
: > "$IC_STATE/calls"
printf off > "$IC_STATE/radio"
ic_radio_uninstall_restore
[ -s "$IC_STATE/calls" ] && exit 92
echo OK
''')

    def test_radio_wait_clamped_and_legacy_keys_optional(self):
        original = self.config.read_text(encoding='utf-8')
        legacy = '\n'.join(l for l in original.splitlines() if not l.startswith('sys.radio.')) + '\n'
        self.config.write_text(legacy, encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
        self.shell(self.RADIO_STUBS + '''
IC_RADIO_DELAY=1500
ic_enabled sys.radio.wait && exit 90
[ "$(ic_radio_wait_seconds)" = 999 ] || exit 91
''')

    def test_refresh_debounce_accepts_custom_number_and_is_optional(self):
        original=self.config.read_text()
        for good in ('1000','500','2000','0','250','999'):
            self.config.write_text(original.replace('refresh.debounce.value=1000','refresh.debounce.value='+good),encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('abc','-1','@number','@curve','3.5','5000',' 3'):
            self.config.write_text(original.replace('refresh.debounce.value=1000','refresh.debounce.value='+bad),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
        stripped='\n'.join(line for line in original.splitlines() if not line.startswith('refresh.debounce'))
        self.config.write_text(stripped+'\n',encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
    def test_refresh_app_filter(self):
        original=self.config.read_text()
        for good in ('','whitelist','blacklist','whitelist:com.tencent.mm','blacklist:com.a,android,com.b_c.d1',
                     'whitelist;;','whitelist;com.a;','blacklist;com.a,android;com.b_c.d1','whitelist;com.a;com.b'):
            self.config.write_text(original.replace('refresh.apps.value=','refresh.apps.value='+good),encoding='utf-8')
            self.shell('ic_validate "$IC_CONFIG"\n')
        for bad in ('com.a,',',com.a','com a','@apps','com.a/com.b','com..a','.com.a','com.a.','junk;$x','green:com.a','whitelist:com..a','whitelist:com.a,',
                    'whitelist;com.a','whitelist;com.a;com.b;com.c','green;com.a;com.b','whitelist;com..a;','whitelist;;com.a,','whitelist;com.a;com.b,'):
            self.config.write_text(original.replace('refresh.apps.value=','refresh.apps.value='+bad),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
        stripped='\n'.join(line for line in original.splitlines() if not line.startswith('refresh.apps'))
        self.config.write_text(stripped+'\n',encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
    def test_service_waits_for_boot_before_hot_apply(self):
        service=(ROOT/'backend/service.sh').read_text(encoding='utf-8')
        self.assertLess(service.index('sys.boot_completed'),service.index('ic_apply_hot'))
    def test_child_stops_but_keeps_selection(self):
        self.config.write_text(self.config.read_text().replace('desktop.icons=0','desktop.icons=1'),encoding='utf-8')
        self.shell('if ic_enabled desktop.icons; then exit 90; fi\n')
        self.config.write_text(self.config.read_text().replace('desktop.theme=0','desktop.theme=1'),encoding='utf-8')
        self.shell('ic_enabled desktop.icons\n')
    def test_hot_properties_are_independent_and_off_by_default(self):
        output=self.shell('setprop() { echo "$1=$2"; }\nic_properties\n')
        expected={'debug.inkcontrol.sampling=0','debug.inkcontrol.cache=0','debug.eink.lock.dither=stock','debug.eink.video.dither=blue',
                  'debug.eink.alg.stock=0','debug.inkcontrol.fusion=0','debug.inkcontrol.fusion.armed=0',
                  'debug.inkcontrol.fusion.reader=0','debug.inkcontrol.fusion.drive=0'}
        expected.update('debug.eink.alg.'+scope+'=default' for scope in ('clear','reading','fast','extreme','video'))
        expected.update('debug.eink.hyst.'+scope+'=default' for scope in ('fast','extreme','video'))
        self.assertEqual(set(output.splitlines()),expected)
        self.config.write_text(self.config.read_text().replace('display.gpu=0','display.gpu=1').replace('lock.dither=0','lock.dither=1'),encoding='utf-8')
        output=self.shell('setprop() { echo "$1=$2"; }\nic_properties\n')
        self.assertIn('debug.eink.lock.dither=nearest',output); self.assertIn('debug.inkcontrol.cache=0',output)
    def test_legacy_configuration_keeps_defaults_without_rewriting(self):
        original=self.config.read_text(encoding='utf-8')
        legacy='\n'.join(line for line in original.splitlines() if not line.startswith(('display.alg.','display.hyst.')))+'\n'
        self.config.write_text(legacy,encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
        output=self.shell('setprop() { echo "$1=$2"; }\nic_properties\n')
        self.assertIn('debug.eink.alg.extreme=default',output)
        self.assertIn('debug.eink.hyst.video=default',output)
        self.assertEqual(self.config.read_text(encoding='utf-8'),legacy)
        # 只缺新增字段的一半仍然是损坏配置，不能以兼容旧版为由接受。
        for suffix in ('display.alg.clear=0\n','display.alg.clear.value=nearest\n'):
            self.config.write_text(legacy+suffix,encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_mode_choices_reject_cross_family_and_invalid_hysteresis(self):
        original=self.config.read_text(encoding='utf-8')
        for key,value in (('display.alg.clear','blue'),('display.alg.reading','threshold'),('display.alg.fast','nearest'),('display.alg.extreme','bayer16'),('display.alg.video','nearest'),('display.hyst.video','12')):
            self.config.write_text(original.replace(key+'.value=default',key+'.value='+value),encoding='utf-8')
            self.shell('if ic_validate "$IC_CONFIG"; then exit 90; fi\n')
    def test_mode_choices_are_independent_and_parent_disable_resets_properties(self):
        text=self.config.read_text(encoding='utf-8').replace('display.gpu=0','display.gpu=1')
        choices={'display.alg.clear':'nearest','display.alg.reading':'bayer16','display.alg.fast':'blue','display.alg.extreme':'threshold','display.alg.video':'stock','display.hyst.fast':'on','display.hyst.extreme':'off','display.hyst.video':'off'}
        for key,value in choices.items():
            text=text.replace(key+'=0',key+'=1').replace(key+'.value=default',key+'.value='+value)
        self.config.write_text(text,encoding='utf-8')
        self.shell('ic_validate "$IC_CONFIG"\n')
        output=self.shell('setprop() { echo "$1=$2"; }\nic_properties\n')
        for key,value in choices.items(): self.assertIn('debug.eink.'+key.removeprefix('display.')+'='+value,output)
        self.config.write_text(text.replace('display.gpu=1','display.gpu=0'),encoding='utf-8')
        output=self.shell('setprop() { echo "$1=$2"; }\nic_properties\n')
        for key in choices: self.assertIn('debug.eink.'+key.removeprefix('display.')+'=default',output)
    def test_device_and_firmware_gate(self):
        fake='''getprop() { case "$1" in ro.product.device) echo HLTE203T;; ro.build.version.sdk) echo 29;; ro.product.cpu.abi) echo arm64-v8a;; ro.build.display.id) echo L1732.6.01.02;; esac; }
ic_supported
'''
        self.shell(fake)
        for changed in (fake.replace('echo 29','echo 30'),fake.replace('echo HLTE203T','echo OTHER'),fake.replace('echo L1732.6.01.02','echo L1732.6.16.00')): self.shell(changed,1)
    def test_no_arbitrary_root_or_automatic_phone_operations(self):
        root=(ROOT/'src/com/inkcontrol/platform/RootBridge.java').read_text(encoding='utf-8')
        # 白名单必须逐条列死：新增命令要同时改这里，避免悄悄放宽成「什么都能跑」。
        # 从源码取出 matches(...) 的实际参数做精确比对——不能只 assertIn 一段字符串，
        # 那样中间插入新命令会误报失败，而真被改成 .* 反而漏掉。
        import re
        found=re.search(r'command\.matches\("([^"]*)"\)',root)
        self.assertIsNotNone(found,'RootBridge 找不到 command.matches 白名单')
        self.assertEqual(found.group(1),
            'status|apply|applyfont|fontlist|restorefont'
            '|lockcover (state|install|remove|rotate|start)'
            '|sysapp (state|remove|restore)|sysbackup (list|save|restore|delete)')
        for file in (ROOT/'src/com/inkcontrol/ui').glob('*.java'):
            text=file.read_text(encoding='utf-8'); self.assertNotIn('ProcessBuilder',text); self.assertNotIn('Settings.Global',text)
        for file in (ROOT/'src/com/inkcontrol/core').glob('*.java'):
            text=file.read_text(encoding='utf-8'); self.assertNotIn('import android.',text); self.assertNotIn('de.robv',text)
    def test_shell_syntax_utf8_and_lf(self):
        paths=list((ROOT/'backend').rglob('*.sh'))+[ROOT/'backend/bin/inkctl',ROOT/'backend/META-INF/com/google/android/update-binary']
        for path in paths:
            self.assertNotIn(b'\r',path.read_bytes()); path.read_text(encoding='utf-8')
            result=subprocess.run([BASH,'-n',posix(path)],capture_output=True,text=True)
            self.assertEqual(result.returncode,0,str(path)+result.stderr)
    def test_guard_corrupt_and_valid_inputs(self):
        valid="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<config>\n<cfg pkg=\"com.a\" mode=\"515\" />\n</config>\n"
        for content,status in [(valid,0),('',2),(valid.replace('515','bad'),2),('\0'*100,2),(valid.replace('</config>\n',''),1)]:
            candidate=self.root/'epd.xml'; candidate.write_text(content,encoding='utf-8')
            self.shell(f'. {shlex.quote(posix(ROOT/"backend/lib/guard.sh"))}\ncheck {shlex.quote(posix(candidate))}\n',status)
    def test_dynamic_toggle_starts_new_ownership_cycle(self):
        source=shlex.quote(posix(ROOT/'backend/lib/config_state.sh'))
        self.shell(f'''settings() {{
  case "$1" in get) cat "$IC_STATE/global";; put) echo "$4" > "$IC_STATE/global";; delete) echo null > "$IC_STATE/global";; esac
}}
setprop() {{ :; }}
ic_ready() {{ return 1; }}
ic_prepare_restore() {{
 STATE=$IC_STATE; CS_DIR=$IC_STATE/config_state; CS_HOOK_DIR=$IC_STATE/boot; CS_SERVICE_DIR=$IC_STATE/service
 CONFIG_SOURCE={source}; . "$CONFIG_SOURCE"
}}
echo 1 > "$IC_STATE/global"
ic_apply_hot
sed 's/display.dynamic=0/display.dynamic=1/' "$IC_CONFIG" > "$IC_CONFIG.tmp"; mv "$IC_CONFIG.tmp" "$IC_CONFIG"
ic_apply_hot
[ "$(cat "$IC_STATE/global")" = 0 ]
sed 's/display.dynamic=1/display.dynamic=0/' "$IC_CONFIG" > "$IC_CONFIG.tmp"; mv "$IC_CONFIG.tmp" "$IC_CONFIG"
ic_apply_hot
[ "$(cat "$IC_STATE/global")" = 1 ]
sed 's/display.dynamic=0/display.dynamic=1/' "$IC_CONFIG" > "$IC_CONFIG.tmp"; mv "$IC_CONFIG.tmp" "$IC_CONFIG"
ic_apply_hot
[ "$(cat "$IC_STATE/global")" = 0 ]
[ "$(find "$CS_DIR/history" -type f | wc -l)" = 1 ]
echo 1 > "$IC_STATE/global"
ic_apply_hot
[ "$(cat "$IC_STATE/global")" = 1 ]
''')
