from pathlib import Path
import json
import os
import subprocess
import sys

# Usage: python tools/validate.py PACK.zip LOG.txt PRISMLAUNCHER_DIR
BASE = Path(sys.argv[3]).resolve()
WORK = Path(__file__).parent
CLIENT = BASE / 'libraries/com/mojang/minecraft/26.4/minecraft-26.4-client.jar'
if not CLIENT.is_file():
    sys.exit(f'Install and run Minecraft 26.4 in PrismLauncher first (missing {CLIENT}).')
classpath = [str(CLIENT)]
for metadata in ['meta/net.minecraft/26.4.json', 'meta/org.lwjgl3/3.4.3-mojang.json']:
    for lib in json.loads((BASE / metadata).read_text())['libraries']:
        group, artifact, version, *classifier = lib['name'].split(':')
        if 'natives-' in ':'.join([artifact, *classifier]) and not (artifact.endswith('natives-windows') or classifier == ['natives-windows']):
            continue
        suffix = '-' + classifier[0] if classifier else ''
        path = BASE / 'libraries' / group.replace('.', '/') / artifact / version / f'{artifact}-{version}{suffix}.jar'
        if path.exists():
            classpath.append(str(path))
cp = os.pathsep.join(classpath)
java = BASE / 'java/java-runtime-epsilon/bin'
log = Path(sys.argv[2]).resolve()
result = subprocess.run(
    [str(java / 'java.exe'), '--enable-native-access=ALL-UNNAMED', '-cp', cp,
     str(WORK / 'ValidatePack.java'), str(Path(sys.argv[1]).resolve()), str(CLIENT)],
    cwd=log.parent, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
)
log.write_bytes(result.stdout)
print(result.stdout.decode('utf-8', errors='replace'))
sys.exit(result.returncode)
