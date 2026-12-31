"""Copia o jar do Baritone (Fabric) para a pasta mods do Minecraft, substituindo se ja existir.

Uso:
    python scripts/install_mod.py                 # usa os valores padrao
    python scripts/install_mod.py <jar> <mods>    # jar e pasta mods personalizados
"""
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_JAR = ROOT / "dist" / "baritone-api-fabric-1.13.1.jar"
DEFAULT_MODS = Path(r"C:\Users\masterbug\AppData\Roaming\.minecraft\mods")


def main() -> int:
    jar = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_JAR
    mods = Path(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_MODS

    if not jar.is_file():
        print(f"ERRO: jar nao encontrado: {jar}\nRode o build primeiro (gradlew build).")
        return 1

    mods.mkdir(parents=True, exist_ok=True)
    dest = mods / jar.name
    replaced = dest.exists()
    shutil.copy2(jar, dest)  # sobrescreve se ja existir

    print(("Substituido: " if replaced else "Copiado: ") + str(dest))
    return 0


if __name__ == "__main__":
    sys.exit(main())
