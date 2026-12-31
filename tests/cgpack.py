"""Indexed, checksummed CGSE corpus blocks. Python standard library only.

The only shared unit between members is a compression block. Offsets are
computed from lengths. Reading one member never decodes its predecessors.
Names are logical IDs, not paths to open on the host.
"""
import hashlib
import io
import lzma
import os
from pathlib import Path
import struct
import tempfile

MAGIC = b'CGPK\x01\r\n\x1a'
HEADER = struct.Struct('<8sII32s')
MAX_BLOCK = 32 << 20
MAX_INDEX = 32 << 20


def uint(out, n):
    """Unsigned, canonical LEB128. Counts can exceed machine word size."""
    if type(n) is not int or n < 0 or n.bit_length() > 16384:
        raise ValueError("Expected a supported unsigned integer")
    while n >= 128:
        out.append(128 | (n & 127))
        n >>= 7
    out.append(n)


class Cursor:
    def __init__(self, buf):
        self.buf = buf
        self.pos = 0

    def take(self, size):
        end = self.pos + size
        if size < 0 or end > len(self.buf):
            raise ValueError('Truncated record')
        raw = self.buf[self.pos:end]
        self.pos = end
        return raw

    def uint(self):
        n = shift = 0
        while self.pos < len(self.buf):
            b = self.buf[self.pos]
            self.pos += 1
            if b < 128:
                if shift and not b:
                    raise ValueError('Redundant varint digit')
                if shift + b.bit_length() > 16384:
                    raise ValueError('Oversized integer')
                return n | b << shift
            n |= (b & 127) << shift
            shift += 7
            # Larger than the 4300 decimal digits Python accepts by default.
            if shift > 16384:
                raise ValueError('Oversized integer')
        raise ValueError('Missing varint digit')

    def finish(self):
        if self.pos != len(self.buf):
            raise ValueError('Trailing record data')


def _check_name(name):
    if (not name or any(c in name for c in '\0\\:') or
            any(p in ('', '.', '..') for p in name.split('/'))):
        raise ValueError(f'Invalid member name {name!r}')


def _xz(raw):
    # One dictionary per block. Use at most its actual decoded size (rounded up).
    size = max(1 << 16, 1 << (len(raw) - 1).bit_length())
    return lzma.compress(raw, filters=[dict(id=lzma.FILTER_LZMA2, preset=6, dict_size=size)])


def _decode(raw, maximum):
    try:
        decoder = lzma.LZMADecompressor(format=lzma.FORMAT_XZ, memlimit=MAX_BLOCK * 2)
        data = decoder.decompress(raw, max_length=maximum + 1)
    except lzma.LZMAError as exc:
        raise ValueError("Damaged CGPK block") from exc
    if len(data) > maximum or not decoder.eof or decoder.unused_data:
        raise ValueError("Malformed CGPK block boundary")
    return data


def write(path, members, block_size=1 << 20):
    """Consume ordered (name, bytes or bytes iterator) pairs and replace atomically."""
    if not 1 <= block_size <= MAX_BLOCK:
        raise ValueError('Invalid block size')
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = tempfile.NamedTemporaryFile(dir=path.parent, delete=False)
    try:
        with tmp:
            tmp.write(bytes(HEADER.size))
            blocks = []
            entries = {}
            buf = bytearray()

            def flush():
                block = _xz(buf)
                tmp.write(block)
                blocks.append(len(block))
                buf.clear()

            for name, source in members:
                _check_name(name)
                if name in entries:
                    raise ValueError(f'Duplicate member {name}')
                length = 0
                if isinstance(source, (bytes, bytearray, memoryview)):
                    source = (source,)
                for raw in source:
                    piece = memoryview(raw)
                    if piece.itemsize != 1 or piece.ndim != 1:
                        raise ValueError('Expected a byte stream')
                    length += len(piece)
                    while piece:
                        n = min(block_size - len(buf), len(piece))
                        buf.extend(piece[:n])
                        piece = piece[n:]
                        if len(buf) == block_size:
                            flush()
                entries[name] = length
            if buf:
                flush()
            index = bytearray()
            uint(index, len(blocks))
            for size in blocks:
                uint(index, size)
            uint(index, len(entries))
            for name, size in entries.items():
                raw = name.encode('utf-8')
                uint(index, len(raw))
                index.extend(raw)
                uint(index, size)
            if len(index) > MAX_INDEX:
                raise ValueError('Split this archive into smaller volumes')
            packed = _xz(index)
            tmp.write(packed)
            tmp.seek(0)
            tag = struct.pack('<I', block_size)
            tmp.write(HEADER.pack(MAGIC, block_size, len(packed), hashlib.sha256(tag + packed).digest()))
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


class Pack:
    """Immutable member index. At most one decoded block retained per reader."""
    def __init__(self, path):
        self.path = Path(path)
        self._cached = (None, None)
        self._members = {}
        with self.path.open('rb') as src:
            header = src.read(HEADER.size)
            if len(header) != HEADER.size:
                raise ValueError('Truncated CGPK header')
            magic, self.block_size, length, signature = HEADER.unpack(header)
            if magic != MAGIC or not 1 <= self.block_size <= MAX_BLOCK or length > MAX_INDEX + (1 << 20):
                raise ValueError('Unsupported CGPK header')
            limit = src.seek(0, 2) - length
            if limit < HEADER.size:
                raise ValueError('Truncated CGPK index')
            src.seek(limit)
            raw = src.read(length)
        tag = struct.pack('<I', self.block_size)
        if hashlib.sha256(tag + raw).digest() != signature:
            raise ValueError('Corrupt CGPK directory')
        index = Cursor(_decode(raw, MAX_INDEX))
        self._offsets = [HEADER.size]
        for _ in range(index.uint()):
            size = index.uint()
            if not 0 < size <= self.block_size + (1 << 20):
                raise ValueError('Invalid CGPK block length')
            self._offsets.append(self._offsets[-1] + size)
        if self._offsets[-1] != limit:
            raise ValueError('Invalid data extent')
        self.length = 0
        for _ in range(index.uint()):
            name = index.take(index.uint()).decode('utf-8')
            _check_name(name)
            if name in self._members:
                raise ValueError('Duplicate member')
            n = index.uint()
            self._members[name] = self.length, n
            self.length += n
        index.finish()
        if (self.length + self.block_size - 1) // self.block_size != len(self._offsets) - 1:
            raise ValueError('Invalid logical length')

    def __iter__(self):
        return iter(self._members)

    def size(self, name):
        return self._members[name][1]

    def _block(self, number):
        key, data = self._cached
        if number == key:
            return data
        start, end = self._offsets[number:number + 2]
        with self.path.open('rb') as src:
            src.seek(start)
            raw = src.read(end - start)
        size = min(self.block_size, self.length - number * self.block_size)
        data = _decode(raw, size)
        if len(data) != size:
            raise ValueError('Incorrect decoded length')
        self._cached = (number, data)
        return data

    def chunks(self, name):
        pos, left = self._members[name]
        while left:
            number, offset = divmod(pos, self.block_size)
            block = self._block(number)
            n = min(left, len(block) - offset)
            yield memoryview(block)[offset:offset + n]
            pos += n
            left -= n

    def read(self, name):
        return b''.join(self.chunks(name))

    def open(self, name):
        return io.BufferedReader(_Input(self.chunks(name)))


class _Input(io.RawIOBase):
    def __init__(self, chunks):
        self.chunks = chunks
        self.pending = None

    def readable(self):
        return True

    def readinto(self, buf):
        if not self.pending:
            self.pending = next(self.chunks, None)
            if not self.pending:
                return 0
        n = min(len(buf), len(self.pending))
        buf[:n] = self.pending[:n]
        self.pending = self.pending[n:]
        return n
