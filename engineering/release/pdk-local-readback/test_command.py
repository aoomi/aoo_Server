from readback import BASIC,ROOT,build,tempfile,Path,subprocess
from test_verify import rows
with tempfile.TemporaryDirectory() as tmp:
    fixture=Path(tmp)/'synthetic.tsv'
    fixture.write_text(''.join('\t'.join(r)+'\n' for r in rows))
    subprocess.run([*build(Path(tmp),test=True),'ReadbackTest',fixture],cwd=ROOT,env=BASIC,check=True)
