#!/usr/bin/env python3
"""Use the phone's remote editor through an isolated USB connection."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from uuid import uuid4


def exercise(url, pin, folder):
    cookies = folder / 'session'

    def request(path, data=None, status=200):
        # The server creates a new self-signed identity for each session.
        cmd = ['curl', '--disable', '--silent', '--show-error', '--http1.1', '--noproxy', '*',
               '--insecure', '--pinnedpubkey', pin, '--max-time', '45', '--cookie-jar', cookies,
               '--write-out', '%{http_code}', url + path]
        if cookies.exists():
            cmd += ['--cookie', cookies]
        if data is not None:
            cmd += ['--json', json.dumps(data)]
        result = subprocess.check_output(cmd)
        if int(result[-3:]) != status:
            raise RuntimeError(f'{path} HTTP {result[-3:]!r} {result[:240]!r}')
        return result[:-3]

    def get(path):
        return json.loads(request(path))

    def command(revision, **fields):
        return dict(requestID=str(uuid4()), revision=revision, **fields)

    def once(path, body):
        result = request(path, body)
        assert request(path, body) == result, path
        return json.loads(result)

    assert get('/get-api-doc')['api'] == 'YouRec/1'
    original = get('/timeline')
    assert original['video'] and original['audio']
    source = original['sources'][0]['id']
    assert request('/frame?time=1&source=' + source).startswith(b'\xff\xd8')
    def check_sheet(mode):
        sheet = get('/sheet?size=4&mode=' + mode)
        assert sheet['tiles'] and request(sheet['image']).startswith(b'\xff\xd8')

    for mode in ('even', 'hybrid', 'shots'):
        check_sheet(mode)
    request('/sheet?size=4&mode=joins', status=422)
    print('PASS paired HTTPS client reads frames and sheets and rejects joins on a single clip')
    copy = once('/duplicate', command(original['revision'], name='QA copy'))
    assert copy['projectID'] != original['projectID']
    assert len(get('/projects')['projects']) == 2
    revision = copy['revision']
    ops = [dict(op='assemble', ranges=[dict(start=1, end=3), dict(start=4, end=5)]),
           dict(op='reframe', shape='portrait')]
    draft = json.loads(request('/draft', command(revision, operations=ops)))
    assert get('/timeline')['revision'] == revision and abs(draft['duration'] - 3) < .001
    frame = request('/frame?time=1&draft=' + draft['draft'])
    movie = folder / 'review.mp4'
    movie.write_bytes(request('/audition?start=0&end=1&draft=' + draft['draft']))
    probe = json.loads(subprocess.check_output(['ffprobe', '-v', 'error', '-show_streams',
                                                '-show_format', '-of', 'json', movie]))
    assert {s['codec_type'] for s in probe['streams']} == {'video', 'audio'}
    assert abs(float(probe['format']['duration']) - 1) < .1
    print('PASS duplicate retry, independent draft and one-second audiovisual audition')
    commit = once('/commit', command(revision, draft=draft['draft']))
    assert commit['canUndo'] and request('/frame?time=1') == frame
    request('/seek', command(revision, time=1), status=409)
    edited = get('/timeline')
    assert edited['canvas'][1] > edited['canvas'][0] and abs(edited['duration'] - 3) < .001
    check_sheet('joins')
    print('PASS commit retry, draft image equality, cut sheet and stale edit rejection')
    rev = edited['revision']
    request('/seek', command(rev, time=.4))
    request('/play', command(rev))
    time.sleep(.45)
    pause = json.loads(request('/pause', command(rev)))
    at = pause['time']
    assert not pause['playing'] and .4 < at < 2 and get('/timeline')['playhead'] == at
    cut = once('/edits', command(rev, operations=[dict(op='split', time=at)]))
    now = get('/timeline')
    for track in ('video', 'audio'):
        assert any(abs(item['start'] - at) <= 1 / 240000 for item in now[track])
    print('PASS cuts on linked tracks stay at the paused playback position')
    job = json.loads(request('/export', command(cut['revision']), status=202))
    deadline = time.monotonic() + 60
    while job['state'] == 'running' and time.monotonic() < deadline:
        time.sleep(.2)
        job = get('/job?id=' + job['id'])
    assert job['state'] == 'complete' and job['progress'] == 1, job
    request('/open', command(cut['revision'], projectID=original['projectID']))
    assert get('/timeline')['revision'] == original['revision']
    print('PASS remote export completes and reopening the source preserves its revision')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', default=os.environ.get('ANDROID_SERIAL'))
    parser.add_argument('--package', required=True)
    args = parser.parse_args()
    if not re.fullmatch(r'org\.myrec\.app\.[\w.]+', args.package):
        parser.error('Use a separate debug package with an application ID suffix')
    sdk = Path(os.environ.get('ANDROID_HOME', Path.home() / 'Android/Sdk'))
    adb = [sdk / 'platform-tools/adb'] + (['-s', args.serial] if args.serial else [])
    session = str(uuid4())
    port = subprocess.check_output(adb + ['forward', 'tcp:0', 'tcp:7777'], text=True).strip()
    cmd = adb + ['shell', 'am', 'instrument', '-w', '-e', 'suite', 'remote-editor',
                 '-e', 'testSessionId', session, args.package + '.test/org.myrec.app.DeviceTests']
    try:
        with tempfile.TemporaryDirectory() as work, subprocess.Popen(cmd, stdout=subprocess.PIPE, text=True) as phone:
            try:
                for line in phone.stdout:
                    if line.startswith('READY '):
                        exercise('https://127.0.0.1:' + port, line.split()[1], Path(work))
                        subprocess.run(adb + ['shell', 'run-as', args.package, 'touch',
                                              f'cache/test-projects/{session}/client-done'], check=True)
                        break
                    print(line, end='')
                result, _ = phone.communicate(timeout=30)
                print(result, end='')
                if phone.returncode or 'FAIL ' in result or 'PASS ' not in result:
                    raise SystemExit('Remote editor check failed')
            finally:
                if phone.poll() is None:
                    subprocess.run(adb + ['shell', 'am', 'force-stop', args.package], timeout=10)
                    phone.kill()
    finally:
        subprocess.run(adb + ['forward', '--remove', 'tcp:' + port], check=True)


if __name__ == '__main__':
    main()
