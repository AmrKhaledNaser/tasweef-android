"""The test's screenshots, made small and printed into the run's log (one line each)."""
import base64, io, os, sys
from PIL import Image

for name in ('2-after-play', '3-shade', '4-paused', '5-lock', '6-open-notification'):
    path = f'{sys.argv[1]}/{name}.png'
    if not os.path.exists(path):
        continue
    img = Image.open(path).convert('RGB')
    img.thumbnail((432, 960))
    buf = io.BytesIO()
    img.save(buf, 'JPEG', quality=72)
    print(f'PICTURE {name} {base64.b64encode(buf.getvalue()).decode()}')
