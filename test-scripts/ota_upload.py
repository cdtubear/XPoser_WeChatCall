import http.cookiejar, urllib.request, urllib.parse, uuid, os, sys
base=os.environ.get('XPW_TEST_BASE','http://192.168.100.5:5707')
binpath=os.environ.get('XPW_FW_BIN',r'D:\project\Arduino\esp32-c3\wifi_keypad_hotpoint_ble_led\build\releases\1.4.22\wifi_keypad_hotpoint_ble_led_1.4.22.bin')
cj=http.cookiejar.CookieJar()
op=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
data=urllib.parse.urlencode({'pass':os.environ.get('XPW_TEST_PASS','')}).encode()
op.open(urllib.request.Request(base+'/login',data=data,method='POST'),timeout=10).read()
boundary='----doubao'+uuid.uuid4().hex
with open(binpath,'rb') as f: fb=f.read()
parts=[]
parts.append(('--'+boundary+'\r\nContent-Disposition: form-data; name="firmware"; filename="fw.bin"\r\nContent-Type: application/octet-stream\r\n\r\n').encode())
parts.append(fb)
parts.append(('\r\n--'+boundary+'--\r\n').encode())
body=b''.join(parts)
req=urllib.request.Request(base+'/api/ota/upload',data=body,method='POST')
req.add_header('Content-Type','multipart/form-data; boundary='+boundary)
req.add_header('Content-Length',str(len(body)))
req.add_header('X-Fw-Size',str(len(fb)))
try:
    r=op.open(req,timeout=120)
    print(r.status, r.read().decode('utf-8','replace'))
except Exception as e:
    print('ERR',e)
    if hasattr(e,'read'):
        print(e.read().decode('utf-8','replace'))
