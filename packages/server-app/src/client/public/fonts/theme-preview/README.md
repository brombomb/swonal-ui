# Theme preview fonts

Latin subsets of two of the fonts the kiosk bundles (`packages/android-kiosk/app/src/main/res/font/`), so the Companion's Themes page can preview a theme in its font. Only the preview uses them; the browser downloads one only when a preview shows that font. Inter comes from the page's usual font stack.

| File | From | License |
| --- | --- | --- |
| `atkinson_hyperlegible_next_400.woff2`, `atkinson_hyperlegible_next_700.woff2` | Atkinson Hyperlegible Next 2.001 (`atkinson_hyperlegible_next_400/700.ttf`) | SIL OFL 1.1, `AtkinsonHyperlegibleNext-OFL.txt` |
| `barlow_400.woff2`, `barlow_700.woff2` | Barlow 1.408 (`barlow_400/700.ttf`) | SIL OFL 1.1, `Barlow-OFL.txt` |

Sources and upstream commits: `packages/android-kiosk/licenses/fonts/SOURCES.txt`. Neither family has Reserved Font Names, so the subsets keep their names.

Made with fontTools 4.69 (`pip install fonttools brotli`), for each file:

```bash
pyftsubset <family>_<weight>.ttf --flavor=woff2 --no-hinting --desubroutinize \
  --layout-features='kern,liga,calt,tnum,lnum' \
  --unicodes='U+0000-00FF,U+0131,U+0152-0153,U+02BB-02BC,U+02C6,U+02DA,U+02DC,U+2000-206F,U+2074,U+20AC,U+2122,U+2191,U+2193,U+2212,U+2215,U+FEFF,U+FFFD' \
  --output-file=<family>_<weight>.woff2
```
