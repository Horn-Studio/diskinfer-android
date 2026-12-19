import json, os, re, sys, time, urllib.request, urllib.error
from pathlib import Path
SRC=Path(r'F:\Diskinfer\android-client\tools\i18n\source-zh.json')
OUT=Path(r'F:\Diskinfer\android-client\tools\i18n')
API='https://token-plan-cn.xiaomimimo.com/v1/chat/completions'
KEY=os.environ.get('MIMO_KEY','')
MODEL='mimo-v2.6-pro'
def call(batch):
    payload={
      'model':MODEL,
      'messages':[
        {'role':'system','content':'You are a professional software localization engine. Translate UI strings from Simplified Chinese. Return STRICT JSON only, no markdown. Preserve exactly all Kotlin/JS template fragments such as ${...}, {{...}}, %s, %d, {name}, HTML tags, punctuation style and emoji. Do not translate code identifiers, URLs, file names or protocol words. Use concise UI wording. For zhTW use natural Traditional Chinese used in Taiwan.'},
        {'role':'user','content':'Translate each item. Return {"items":[{"id":<id>,"en":"<English>","zhTW":"<Traditional Chinese>"}]} only.\nINPUT='+json.dumps(batch,ensure_ascii=False)}
      ],
      'temperature':0,
      'max_tokens':8000,
      'thinking':{'type':'enabled'},
      'reasoning_effort':'high'
    }
    req=urllib.request.Request(API,data=json.dumps(payload,ensure_ascii=False).encode('utf-8'),headers={'Authorization':'Bearer '+KEY,'Content-Type':'application/json'},method='POST')
    with urllib.request.urlopen(req,timeout=300) as r:
        obj=json.loads(r.read().decode('utf-8','replace'))
    content=obj['choices'][0]['message']['content'].strip()
    content=re.sub(r'^```(?:json)?\s*','',content); content=re.sub(r'\s*```$','',content)
    m=re.search(r'\{.*\}',content,re.S)
    if m: content=m.group(0)
    return json.loads(content)
if len(sys.argv)>1 and sys.argv[1]=='test':
    items=json.loads(SRC.read_text(encoding='utf-8'))['items'][:5]
    print(json.dumps(call([{'id':x['id'],'zh':x['zh']} for x in items]),ensure_ascii=False,indent=2))
    raise SystemExit
src=json.loads(SRC.read_text(encoding='utf-8'))['items']
out_path=OUT/'translations.json'
result={}
if out_path.exists():
    try: result=json.loads(out_path.read_text(encoding='utf-8'))
    except: result={}
missing=[x for x in src if str(x['id']) not in result]
print('total',len(src),'remaining',len(missing),flush=True)
B=20
for start in range(0,len(missing),B):
    batch=missing[start:start+B]
    for attempt in range(3):
        try:
            got=call([{'id':x['id'],'zh':x['zh']} for x in batch])
            items=got.get('items') if isinstance(got,dict) else None
            if not isinstance(items,list): raise ValueError('bad shape')
            by={int(x.get('id')):x for x in items if x.get('id') is not None}
            for x in batch:
                it=by.get(int(x['id']))
                if it and it.get('en') and it.get('zhTW'):
                    result[str(x['id'])]={'zh':x['zh'],'en':str(it['en']),'zhTW':str(it['zhTW'])}
            out_path.write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
            print('batch',start,'ok',len(result),'/',len(src),flush=True)
            break
        except Exception as e:
            print('batch',start,'attempt',attempt,'ERR',e,flush=True); time.sleep(3)
    time.sleep(.5)
print('done',len(result),flush=True)
