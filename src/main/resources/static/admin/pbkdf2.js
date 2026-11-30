/*
 * 纯 JS 的 PBKDF2-HMAC-SHA256 / Base64。
 *
 * 为什么不用 Web Crypto（crypto.subtle）：
 *   crypto.subtle 只在「安全上下文」（HTTPS 或 localhost/127.0.0.1）可用。
 *   配置台常以 http://<内网IP>:8081 访问，此时 crypto.subtle 为 undefined，
 *   用它会导致功能在真实环境中直接不可用。因此这里自实现，
 *   可运行在任何访问方式下。
 *   （crypto.getRandomValues 不受该限制，盐仍用它生成。）
 *
 * 正确性：与 Java 的 SecretKeyFactory("PBKDF2WithHmacSHA256") 输出必须逐字节一致，
 * 已用已知向量校验（password=admin, salt=spgw-admin-reset, 120000 次
 *   → c8gId4a29jAR+wS34tB+bHnRdhdmyoFVhJq6AkhrTiI=）。
 */
(function (global) {
  'use strict';

  var SHA256_K = new Uint32Array([
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  ]);

  function rotr(x, n) {
    return (x >>> n) | (x << (32 - n));
  }

  /** SHA-256；输入/输出均为 Uint8Array。 */
  function sha256(bytes) {
    var H = new Uint32Array([
      0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
      0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19
    ]);

    var len = bytes.length;
    var bitLenLo = (len << 3) >>> 0;
    var bitLenHi = Math.floor(len / 536870912) >>> 0; // len*8 / 2^32

    // padding: 0x80 后补零，直到长度 ≡ 56 (mod 64)，再放 8 字节大端位长
    var blocks = ((len + 8) >> 6) + 1;
    var total = blocks * 64;
    var buf = new Uint8Array(total);
    buf.set(bytes);
    buf[len] = 0x80;
    buf[total - 8] = (bitLenHi >>> 24) & 0xff;
    buf[total - 7] = (bitLenHi >>> 16) & 0xff;
    buf[total - 6] = (bitLenHi >>> 8) & 0xff;
    buf[total - 5] = bitLenHi & 0xff;
    buf[total - 4] = (bitLenLo >>> 24) & 0xff;
    buf[total - 3] = (bitLenLo >>> 16) & 0xff;
    buf[total - 2] = (bitLenLo >>> 8) & 0xff;
    buf[total - 1] = bitLenLo & 0xff;

    var W = new Uint32Array(64);
    for (var off = 0; off < total; off += 64) {
      var i;
      for (i = 0; i < 16; i++) {
        var p = off + i * 4;
        W[i] = ((buf[p] << 24) | (buf[p + 1] << 16) | (buf[p + 2] << 8) | buf[p + 3]) >>> 0;
      }
      for (i = 16; i < 64; i++) {
        var x = W[i - 15];
        var y = W[i - 2];
        var s0 = (rotr(x, 7) ^ rotr(x, 18) ^ (x >>> 3)) >>> 0;
        var s1 = (rotr(y, 17) ^ rotr(y, 19) ^ (y >>> 10)) >>> 0;
        W[i] = (W[i - 16] + s0 + W[i - 7] + s1) >>> 0;
      }

      var a = H[0], b = H[1], c = H[2], d = H[3];
      var e = H[4], f = H[5], g = H[6], h = H[7];

      for (i = 0; i < 64; i++) {
        var S1 = (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) >>> 0;
        var ch = ((e & f) ^ (~e & g)) >>> 0;
        var t1 = (h + S1 + ch + SHA256_K[i] + W[i]) >>> 0;
        var S0 = (rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) >>> 0;
        var maj = ((a & b) ^ (a & c) ^ (b & c)) >>> 0;
        var t2 = (S0 + maj) >>> 0;

        h = g; g = f; f = e;
        e = (d + t1) >>> 0;
        d = c; c = b; b = a;
        a = (t1 + t2) >>> 0;
      }

      H[0] = (H[0] + a) >>> 0; H[1] = (H[1] + b) >>> 0;
      H[2] = (H[2] + c) >>> 0; H[3] = (H[3] + d) >>> 0;
      H[4] = (H[4] + e) >>> 0; H[5] = (H[5] + f) >>> 0;
      H[6] = (H[6] + g) >>> 0; H[7] = (H[7] + h) >>> 0;
    }

    var out = new Uint8Array(32);
    for (var j = 0; j < 8; j++) {
      out[j * 4] = (H[j] >>> 24) & 0xff;
      out[j * 4 + 1] = (H[j] >>> 16) & 0xff;
      out[j * 4 + 2] = (H[j] >>> 8) & 0xff;
      out[j * 4 + 3] = H[j] & 0xff;
    }
    return out;
  }

  var HMAC_BLOCK = 64;

  /** 预计算 HMAC 的 ipad/opad，PBKDF2 迭代中复用，避免每次重复构造。 */
  function hmacPads(key) {
    var k = key.length > HMAC_BLOCK ? sha256(key) : key;
    var ipad = new Uint8Array(HMAC_BLOCK);
    var opad = new Uint8Array(HMAC_BLOCK);
    for (var i = 0; i < HMAC_BLOCK; i++) {
      var b = i < k.length ? k[i] : 0;
      ipad[i] = b ^ 0x36;
      opad[i] = b ^ 0x5c;
    }
    return { ipad: ipad, opad: opad };
  }

  function concat(a, b) {
    var out = new Uint8Array(a.length + b.length);
    out.set(a);
    out.set(b, a.length);
    return out;
  }

  /** HMAC-SHA256，使用已预计算的 pads。 */
  function hmacWith(pads, msg) {
    var inner = sha256(concat(pads.ipad, msg));
    return sha256(concat(pads.opad, inner));
  }

  /**
   * PBKDF2-HMAC-SHA256。
   *
   * @param {Uint8Array} password 口令字节
   * @param {Uint8Array} salt     盐字节
   * @param {number} iterations   迭代次数
   * @param {number} dkLen        派生密钥字节数（本项目固定 32）
   */
  function pbkdf2(password, salt, iterations, dkLen) {
    var hLen = 32;
    var blocks = Math.ceil(dkLen / hLen);
    var out = new Uint8Array(blocks * hLen);
    var pads = hmacPads(password);

    for (var i = 1; i <= blocks; i++) {
      var msg = new Uint8Array(salt.length + 4);
      msg.set(salt);
      msg[salt.length] = (i >>> 24) & 0xff;
      msg[salt.length + 1] = (i >>> 16) & 0xff;
      msg[salt.length + 2] = (i >>> 8) & 0xff;
      msg[salt.length + 3] = i & 0xff;

      var u = hmacWith(pads, msg);
      var t = new Uint8Array(u);

      for (var j = 1; j < iterations; j++) {
        u = hmacWith(pads, u);
        for (var k = 0; k < hLen; k++) {
          t[k] ^= u[k];
        }
      }
      out.set(t, (i - 1) * hLen);
    }
    return out.slice(0, dkLen);
  }

  var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

  function base64(bytes) {
    var out = '';
    var i;
    for (i = 0; i + 2 < bytes.length; i += 3) {
      var n = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
      out += B64[(n >>> 18) & 63] + B64[(n >>> 12) & 63] + B64[(n >>> 6) & 63] + B64[n & 63];
    }
    var rest = bytes.length - i;
    if (rest === 1) {
      var a = bytes[i] << 16;
      out += B64[(a >>> 18) & 63] + B64[(a >>> 12) & 63] + '==';
    } else if (rest === 2) {
      var b = (bytes[i] << 16) | (bytes[i + 1] << 8);
      out += B64[(b >>> 18) & 63] + B64[(b >>> 12) & 63] + B64[(b >>> 6) & 63] + '=';
    }
    return out;
  }

  /** UTF-8 编码（口令可能含中文）。 */
  function utf8(str) {
    if (typeof TextEncoder !== 'undefined') {
      return new TextEncoder().encode(str);
    }
    // 极老环境兜底
    var out = [];
    for (var i = 0; i < str.length; i++) {
      var c = str.charCodeAt(i);
      if (c < 0x80) {
        out.push(c);
      } else if (c < 0x800) {
        out.push(0xc0 | (c >> 6), 0x80 | (c & 63));
      } else if (c >= 0xd800 && c <= 0xdbff && i + 1 < str.length) {
        var cp = 0x10000 + ((c - 0xd800) << 10) + (str.charCodeAt(++i) - 0xdc00);
        out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 63), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63));
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
      }
    }
    return new Uint8Array(out);
  }

  /** 生成随机盐（Base64）。getRandomValues 在非安全上下文也可用。 */
  function randomSalt(bytesLen) {
    var n = bytesLen || 16;
    var buf = new Uint8Array(n);
    if (global.crypto && typeof global.crypto.getRandomValues === 'function') {
      global.crypto.getRandomValues(buf);
    } else {
      // 极端兜底：没有 crypto 时退化为 Math.random，并在 UI 上提示
      for (var i = 0; i < n; i++) {
        buf[i] = Math.floor(Math.random() * 256);
      }
    }
    return base64(buf);
  }

  function b64ToBytes(b64) {
    var clean = String(b64 || '').replace(/[^A-Za-z0-9+/]/g, '');
    var out = [];
    for (var i = 0; i < clean.length; i += 4) {
      var c1 = B64.indexOf(clean[i]);
      var c2 = B64.indexOf(clean[i + 1]);
      var c3 = B64.indexOf(clean[i + 2]);
      var c4 = B64.indexOf(clean[i + 3]);
      out.push((c1 << 2) | (c2 >> 4));
      if (c3 >= 0) out.push(((c2 & 15) << 4) | (c3 >> 2));
      if (c4 >= 0) out.push(((c3 & 3) << 6) | c4);
    }
    return new Uint8Array(out);
  }

  var api = {
    sha256: sha256,
    pbkdf2: pbkdf2,
    base64: base64,
    utf8: utf8,
    randomSalt: randomSalt,
    b64ToBytes: b64ToBytes,
    ALGORITHM: 'PBKDF2WithHmacSHA256',
    DEFAULT_ITERATIONS: 120000,
    KEY_BITS: 256
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    global.SpPbkdf2 = api;
  }
})(typeof window !== 'undefined' ? window : this);
