"""Расшифровать локальную копию LETHE. Требуется Python 3 и пакет cryptography."""
import argparse
import base64
import os
from pathlib import Path
import tempfile
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

MAGIC = b"LETHEAES1"
CHUNK = 1024 * 1024

def decrypt(archive, key, destination):
    with archive.open("rb") as source:
        header=source.read(len(MAGIC)+12)
        if len(header)!=len(MAGIC)+12 or not header.startswith(MAGIC):
            raise ValueError("Неподдерживаемый формат архива")
        source.seek(-16,2)
        end=source.tell()
        tag=source.read(16)
        decryptor=Cipher(algorithms.AES(key),modes.GCM(header[len(MAGIC):],tag)).decryptor()
        decryptor.authenticate_additional_data(header)
        source.seek(len(header))
        while source.tell()<end:
            data=source.read(min(CHUNK,end-source.tell()))
            if not data:
                raise ValueError("Архив обрывается до конца данных")
            destination.write(decryptor.update(data))
        destination.write(decryptor.finalize())

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive",type=Path)
    parser.add_argument("key",type=Path,help="Файл с 32-байтным ключом в кодировке Base64")
    parser.add_argument("output",type=Path,help="Новый файл .tar.gz в закрытом каталоге")
    args=parser.parse_args()
    if args.output.exists():
        parser.error("Выходной файл уже существует")
    key=base64.b64decode(args.key.read_bytes().strip(),validate=True)
    if len(key)!=32:
        parser.error("Требуется ключ AES-256")
    with tempfile.NamedTemporaryFile(dir=args.output.parent,delete=False) as dest:
        staging=Path(dest.name)
    try:
        with staging.open("wb") as dest:
            decrypt(args.archive,key,dest)
            dest.flush()
            os.fsync(dest.fileno())
        # Both operations publish the verified file atomically and fail for an existing target.
        if os.name == "nt":
            os.rename(staging,args.output)
        else:
            os.link(staging,args.output)
    finally:
        staging.unlink(missing_ok=True)
    print("Копия расшифрована. Тег подлинности AES-GCM проверен.")

if __name__=="__main__":
    main()
