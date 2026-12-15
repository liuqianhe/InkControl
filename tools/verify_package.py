"""离线复核构建产物和内置后端，不连接设备。"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import zipfile

# 出厂就是「开」的那些键（defaults.txt 里为 1）。这是**校验用的期望值**，不是从源码算出来的：
# 新增一个默认开启的项时必须同时改这里，脚本才会继续通过——故意留一道人工确认。
#   REQUIRED_ON  FeatureCatalog.REQUIRED：没有开关、配置里恒为开启（翻页动画的风格／速度／分块数）
#   DEFAULT_ON   FeatureDefinition.defaultOn：配置里没写过这个键时按开启处理
REQUIRED_ON = {'pageanim.style', 'pageanim.spacing', 'pageanim.bands'}
DEFAULT_ON = {'lock.cover.overlay', 'lock.cover.hint', 'lock.cover.battery', 'lock.cover.status',
              'lock.cover.halo', 'lock.ext.wifi', 'lock.ext.bt', 'lock.ext.audio', 'lock.ext.airplane',
              'pageanim.vkey', 'qs.panel.pinsize', 'qs.panel.status', 'module.autostart'}
ON_BY_DEFAULT = REQUIRED_ON | DEFAULT_ON


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--build',required=True,type=Path);a=p.parse_args()
    manifest=json.loads((a.build/'build-manifest.json').read_text(encoding='utf-8'))
    version=manifest['version'];suffix='-unsigned' if manifest.get('signing')=='unsigned' else ''
    apk=a.build/('InkControl-v'+version+suffix+'.apk');backend=a.build/('inkcontrol_backend-v'+version+suffix+'.zip')
    for name,expected in manifest['artifacts'].items():
        assert hashlib.sha256((a.build/name).read_bytes()).hexdigest()==expected,name
    with zipfile.ZipFile(apk) as app,zipfile.ZipFile(backend) as module:
        assert app.testzip() is None and module.testzip() is None
        assert app.read('assets/inkcontrol_backend.zip')==backend.read_bytes()
        assert app.read('assets/xposed_init').decode().strip()=='com.inkcontrol.platform.HookDispatcher'
        assert 'id=inkcontrol_backend\n' in module.read('module.prop').decode()
        for line in module.read('checksums.sha256').decode().splitlines():
            expected,name=line.split('  ',1)
            assert hashlib.sha256(module.read(name)).hexdigest()==expected,name
        config=module.read('lib/defaults.txt').decode()
        flags=[line for line in config.splitlines() if '=' in line and not line.split('=')[0].endswith('.value') and line.split('=')[0] not in ('version','revision')]
        schema=module.read('lib/features.tsv').decode().splitlines()
        assert len(flags)==len(schema)
        assert {line.split('=')[0] for line in flags}=={line.split('\t')[0] for line in schema}
        # 出厂默认：ON_BY_DEFAULT 里的项必须是 1，其余一律 0。旧版这里写的是「全 =0」，
        # 加进「开机自启」这类默认开启项之后就过期了，r29/r30 的产物必然复核失败。
        assert all(line.endswith(('=1' if line.split('=')[0] in ON_BY_DEFAULT else '=0')) for line in flags), \
            '默认配置与 ON_BY_DEFAULT 不一致（新增默认开启的项要同步本脚本）'
        assert ON_BY_DEFAULT <= {line.split('=')[0] for line in flags}, 'ON_BY_DEFAULT 里的项已不在目录表中'
        assert 'GmsSettingsIconFix.apk' not in {n.filename for n in module.infolist()}, '图标覆盖已下线，不应再打包'
        result={'version':version,'signing':manifest.get('signing','legacy-build'),'apk_sha256':hashlib.sha256(apk.read_bytes()).hexdigest(),'zip_sha256':hashlib.sha256(backend.read_bytes()).hexdigest(),
                'default_off':len(flags)-len(ON_BY_DEFAULT),'default_on':sorted(ON_BY_DEFAULT),'module_checksums':True,'embedded_zip_identical':True}
    (a.build/'package-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n',encoding='utf-8');print(json.dumps(result,ensure_ascii=False))


if __name__=='__main__':main()
