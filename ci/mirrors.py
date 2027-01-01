import gzip,hashlib,json,urllib.request,sys
want=json.load(open('app/src/main/assets/models.json'))
HF=['TelegramMessenger/TinyASR','1038lab/TinyASR','AnosVoldigoad1/TinyASR-Multilingual','avanevis/tinyasr','thoratsr7/TinyASR','nokkela-ai/TinyASR','gessobaran7000/TinyASR']
GH=['jjkp1ltx/tinyasr','kapunakap/tinyasr','slok2024/tinyasr','daizuongkk/tinyasr','agron2017/tinyasr','vihanmapa/tinyasr','oooios/tinyasr','4itsam/tinyasr']
C=['https://raw.githubusercontent.com/e02842384/mudawwin-models/main/models/','https://raw.githubusercontent.com/dkaraush/tinyasr/c2e03f26442ab2e4b9e14c3919a85eede2f86d84/models/']
C+=['https://huggingface.co/%s/resolve/main/models/'%r for r in HF]
C+=['https://raw.githubusercontent.com/%s/main/models/'%r for r in GH]
C+=['https://media.githubusercontent.com/media/chemcoder-2020/TinyASR/main/models/']
def get(u,head=False):
    q=urllib.request.Request(u,headers={'Range':'bytes=0-1'} if head else {})
    return urllib.request.urlopen(q,timeout=60).read()
good=[]
for base in C:
    try:
        assert hashlib.sha256(gzip.decompress(get(base+'ar.tzf.gz'))).hexdigest()==want['ar'],'ar differs'
        missing=[]
        for p in want:
            try: assert get(base+p+'.tzf.gz',True)[:2]==b'\x1f\x8b'
            except Exception: missing.append(p)
        assert not missing,'missing %d packs'%len(missing)
        good.append(base); print('OK',base)
    except Exception as e: print('BAD',base,str(e)[:80])
    if len(good)==10: break
print('::notice title=mirrors::'+'%0A'.join(good))
open('mirrors.txt','w').write('\n'.join(good))
assert len(good)==10,'only %d good sources'%len(good)
