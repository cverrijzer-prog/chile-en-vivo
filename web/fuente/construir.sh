#!/bin/sh
# Arma web/index.html desde fuente/ (pagina.html + app.js), traducido a JavaScript que entienden navegadores
# antiguos de televisores. Uso: sh web/fuente/construir.sh   (necesita npx esbuild)
cd "$(dirname "$0")"
npx --yes esbuild@0.24 app.js --target=chrome58,safari12 --log-level=warning > /tmp/app.compilado.js || exit 1
python3 - <<'P'
p = open('pagina.html', encoding='utf-8').read()
a = open('/tmp/app.compilado.js', encoding='utf-8').read()
open('../index.html', 'w', encoding='utf-8').write(p.replace('/*APP*/', a))
P
echo "listo: web/index.html"
