"use strict";

// Minimal QR Code generator for authenticator enrollment: byte mode, error correction M, mask 0, versions 1-20.
// No external dependencies; returns an SVG string, or "" when the text does not fit.

const QR_ECC_M = [10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26];
const QR_BLOCKS_M = [1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16];
const QR_ALIGN = [
  [], [6, 18], [6, 22], [6, 26], [6, 30], [6, 34], [6, 22, 38], [6, 24, 42], [6, 26, 46], [6, 28, 50],
  [6, 30, 54], [6, 32, 58], [6, 34, 62], [6, 26, 46, 66], [6, 26, 48, 70], [6, 26, 50, 74],
  [6, 30, 54, 78], [6, 30, 56, 82], [6, 30, 58, 86], [6, 34, 62, 90],
];

function qrGfMul(x, y) {
  let z = 0;
  for (let i = 7; i >= 0; i--) {
    z = (z << 1) ^ ((z >>> 7) * 0x11D);
    z ^= ((y >>> i) & 1) * x;
  }
  return z & 0xFF;
}

function qrRsDivisor(degree) {
  const result = new Array(degree).fill(0);
  result[degree - 1] = 1;
  let root = 1;
  for (let i = 0; i < degree; i++) {
    for (let j = 0; j < result.length; j++) {
      result[j] = qrGfMul(result[j], root);
      if (j + 1 < result.length) result[j] ^= result[j + 1];
    }
    root = qrGfMul(root, 0x02);
  }
  return result;
}

function qrRsRemainder(data, degree) {
  const divisor = qrRsDivisor(degree);
  const result = new Array(degree).fill(0);
  for (const b of data) {
    const factor = b ^ result.shift();
    result.push(0);
    for (let i = 0; i < divisor.length; i++) result[i] ^= qrGfMul(divisor[i], factor);
  }
  return result;
}

function qrNumRawDataModules(ver) {
  let result = (16 * ver + 128) * ver + 64;
  if (ver >= 2) {
    const numAlign = Math.floor(ver / 7) + 2;
    result -= (25 * numAlign - 10) * numAlign - 55;
    if (ver >= 7) result -= 36;
  }
  return result;
}

function qrDataCodewords(ver) {
  return Math.floor(qrNumRawDataModules(ver) / 8) - QR_ECC_M[ver - 1] * QR_BLOCKS_M[ver - 1];
}

function qrSvg(text) {
  const bytes = new TextEncoder().encode(text || "");
  let version = 0;
  for (let v = 1; v <= 20; v++) {
    const countBits = v <= 9 ? 8 : 16;
    if (4 + countBits + bytes.length * 8 <= qrDataCodewords(v) * 8) {
      version = v;
      break;
    }
  }
  if (!version) return "";

  const size = 17 + 4 * version;
  const dataCodewords = qrDataCodewords(version);
  const ecLength = QR_ECC_M[version - 1];
  const blockCount = QR_BLOCKS_M[version - 1];
  const rawCodewords = Math.floor(qrNumRawDataModules(version) / 8);

  // ---- data bits: byte mode ----
  const bits = [];
  const appendBits = (val, len) => {
    for (let i = len - 1; i >= 0; i--) bits.push((val >>> i) & 1);
  };
  appendBits(0x4, 4);
  appendBits(bytes.length, version <= 9 ? 8 : 16);
  for (const b of bytes) appendBits(b, 8);
  const capacityBits = dataCodewords * 8;
  for (let i = 0; i < 4 && bits.length < capacityBits; i++) bits.push(0);
  while (bits.length % 8 !== 0) bits.push(0);
  const data = [];
  for (let i = 0; i < bits.length; i += 8) {
    let b = 0;
    for (let j = 0; j < 8; j++) b = (b << 1) | bits[i + j];
    data.push(b);
  }
  for (let pad = 0; data.length < dataCodewords; pad++) data.push(pad % 2 === 0 ? 0xEC : 0x11);

  // ---- Reed-Solomon blocks and interleaving ----
  const numShortBlocks = blockCount - (rawCodewords % blockCount);
  const shortDataLen = Math.floor(rawCodewords / blockCount) - ecLength;
  const blocks = [];
  let offset = 0;
  for (let i = 0; i < blockCount; i++) {
    const len = shortDataLen + (i < numShortBlocks ? 0 : 1);
    const blockData = data.slice(offset, offset + len);
    offset += len;
    blocks.push({ data: blockData, ec: qrRsRemainder(blockData, ecLength) });
  }
  const codewords = [];
  const maxDataLen = shortDataLen + (numShortBlocks < blockCount ? 1 : 0);
  for (let i = 0; i < maxDataLen; i++) {
    for (let b = 0; b < blockCount; b++) {
      if (i < blocks[b].data.length) codewords.push(blocks[b].data[i]);
    }
  }
  for (let i = 0; i < ecLength; i++) {
    for (let b = 0; b < blockCount; b++) codewords.push(blocks[b].ec[i]);
  }

  // ---- matrix ----
  const modules = Array.from({ length: size }, () => new Array(size).fill(false));
  const isFunc = Array.from({ length: size }, () => new Array(size).fill(false));
  const setFunc = (x, y, val) => {
    if (x >= 0 && x < size && y >= 0 && y < size) {
      modules[y][x] = val;
      isFunc[y][x] = true;
    }
  };
  const getBit = (v, i) => ((v >>> i) & 1) !== 0;

  for (let i = 0; i < size; i++) {
    setFunc(6, i, i % 2 === 0);
    setFunc(i, 6, i % 2 === 0);
  }
  const drawFinder = (cx, cy) => {
    for (let dy = -4; dy <= 4; dy++) {
      for (let dx = -4; dx <= 4; dx++) {
        const d = Math.max(Math.abs(dx), Math.abs(dy));
        setFunc(cx + dx, cy + dy, d !== 2 && d !== 4);
      }
    }
  };
  drawFinder(3, 3);
  drawFinder(size - 4, 3);
  drawFinder(3, size - 4);

  const drawAlign = (cx, cy) => {
    for (let dy = -2; dy <= 2; dy++) {
      for (let dx = -2; dx <= 2; dx++) {
        const d = Math.max(Math.abs(dx), Math.abs(dy));
        setFunc(cx + dx, cy + dy, d !== 1);
      }
    }
  };
  const align = QR_ALIGN[version - 1];
  for (let i = 0; i < align.length; i++) {
    for (let j = 0; j < align.length; j++) {
      if ((i === 0 && j === 0) || (i === 0 && j === align.length - 1) || (i === align.length - 1 && j === 0)) continue;
      drawAlign(align[i], align[j]);
    }
  }

  // Format information: EC level M (00), mask 0.
  const dataBits = 0;
  let rem = dataBits;
  for (let i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
  const format = ((dataBits << 10) | rem) ^ 0x5412;
  for (let i = 0; i <= 5; i++) setFunc(8, i, getBit(format, i));
  setFunc(8, 7, getBit(format, 6));
  setFunc(8, 8, getBit(format, 7));
  setFunc(7, 8, getBit(format, 8));
  for (let i = 9; i < 15; i++) setFunc(14 - i, 8, getBit(format, i));
  for (let i = 0; i < 8; i++) setFunc(size - 1 - i, 8, getBit(format, i));
  for (let i = 8; i < 15; i++) setFunc(8, size - 15 + i, getBit(format, i));
  setFunc(8, size - 8, true);

  if (version >= 7) {
    let vrem = version;
    for (let i = 0; i < 12; i++) vrem = (vrem << 1) ^ ((vrem >>> 11) * 0x1F25);
    const vinfo = (version << 12) | vrem;
    for (let i = 0; i < 18; i++) {
      const bit = getBit(vinfo, i);
      const a = size - 11 + (i % 3);
      const b = Math.floor(i / 3);
      setFunc(a, b, bit);
      setFunc(b, a, bit);
    }
  }

  // Data modules, zigzag from bottom-right.
  let bitIndex = 0;
  const maxBits = codewords.length * 8;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let vert = 0; vert < size; vert++) {
      for (let j = 0; j < 2; j++) {
        const x = right - j;
        const upward = ((right + 1) & 2) === 0;
        const y = upward ? size - 1 - vert : vert;
        if (!isFunc[y][x] && bitIndex < maxBits) {
          const b = codewords[bitIndex >>> 3];
          modules[y][x] = ((b >>> (7 - (bitIndex & 7))) & 1) !== 0;
          bitIndex++;
        }
      }
    }
  }

  // Mask 0.
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      if (!isFunc[y][x] && (x + y) % 2 === 0) modules[y][x] = !modules[y][x];
    }
  }

  const border = 4;
  const dim = size + border * 2;
  let path = "";
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      if (modules[y][x]) path += "M" + (x + border) + "," + (y + border) + "h1v1h-1z";
    }
  }
  return '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ' + dim + ' ' + dim
    + '" shape-rendering="crispEdges"><rect width="' + dim + '" height="' + dim
    + '" fill="#fff"/><path d="' + path + '" fill="#000"/></svg>';
}
