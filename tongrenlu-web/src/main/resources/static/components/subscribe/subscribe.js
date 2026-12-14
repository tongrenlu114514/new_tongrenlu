/**
 * 订阅更新表单
 *
 * 访客填自己的服务器酱 SendKey，浏览器先用服务端下发的 RSA 公钥把 SendKey 加密，
 * 再提交给服务端解密——SendKey 不在链路上明文裸奔（本站目前是纯 HTTP）。
 *
 * 服务端收到密文后落库时再用 AES-GCM 加密一次：传输加密 + 存储加密两层。
 * 订阅走双确认：点推送里的链接才算订阅成功；每条通知里都带一键退订链接。
 */
(function () {
  var form = document.getElementById('subscribeForm');
  if (!form) return;

  var input = document.getElementById('subscribeSendKey');
  var msg = document.getElementById('subscribeMsg');
  var btn = form.querySelector('.subscribe__btn');

  // 两代 SendKey 都认：sctp<uid>t…（Server酱³）/ scx-<uid>-…（Server酱 Max）
  var KEY_PATTERN = /^(sctp\d+t[A-Za-z0-9]{8,}|scx-\d+-[A-Za-z0-9_-]{8,})$/;

  var configPromise = null;
  var forgePromise = null;

  function setMsg(text, kind) {
    if (!msg) return;
    msg.textContent = text;
    msg.setAttribute('data-kind', kind || '');
  }

  // 纯 JS 的 RSA 实现（crypto.subtle 只在 HTTPS / localhost 可用，本站是 HTTP）
  function loadForge() {
    if (window.forge) return Promise.resolve(window.forge);
    if (!forgePromise) {
      forgePromise = new Promise(function (resolve, reject) {
        var script = document.createElement('script');
        script.src = 'components/subscribe/forge.min.js';
        script.onload = function () { resolve(window.forge); };
        script.onerror = function () {
          forgePromise = null;
          reject(new Error('加密组件加载失败，请稍后再试'));
        };
        document.head.appendChild(script);
      });
    }
    return forgePromise;
  }

  // 取服务端下发的公钥与算法
  function loadConfig() {
    if (!configPromise) {
      configPromise = fetch('api/subscribe/config', { cache: 'no-store' })
        .then(function (res) { return res.json(); })
        .catch(function () {
          configPromise = null;
          return { rsa: false };
        });
    }
    return configPromise;
  }

  // RSA-OAEP(SHA-256 / MGF1-SHA-256) 加密，与服务端一致
  function rsaEncrypt(publicKeyBase64, text) {
    var pem = '-----BEGIN PUBLIC KEY-----\n' + publicKeyBase64 + '\n-----END PUBLIC KEY-----';
    var publicKey = window.forge.pki.publicKeyFromPem(pem);
    var encrypted = publicKey.encrypt(window.forge.util.encodeUtf8(text), 'RSA-OAEP', {
      md: window.forge.md.sha256.create(),
      mgf1: { md: window.forge.md.sha256.create() }
    });
    return window.forge.util.encode64(encrypted);
  }

  form.addEventListener('submit', function (event) {
    event.preventDefault();

    var sendKey = (input && input.value ? input.value : '').trim();
    if (!sendKey) {
      setMsg('请填写你的服务器酱 SendKey', 'warn');
      if (input) input.focus();
      return;
    }
    if (!KEY_PATTERN.test(sendKey)) {
      setMsg('SendKey 格式不正确，应形如 sctp… 或 scx-…', 'warn');
      if (input) input.focus();
      return;
    }

    if (btn) btn.disabled = true;
    setMsg('正在加密并提交…', '');

    Promise.all([loadConfig(), loadForge()])
      .then(function (parts) {
        var config = parts[0];
        if (!config || config.rsa !== true || !config.publicKey) {
          // 没有加密通道就不提交：SendKey 绝不走明文
          throw new Error('订阅服务未启用加密，已阻止提交（请联系维护者）');
        }
        return rsaEncrypt(config.publicKey, sendKey);
      })
      .then(function (cipherText) {
        return fetch('api/subscribe', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ sendKey: cipherText })
        })
          .then(function (res) {
            return res.json().catch(function () { return {}; }).then(function (data) {
              return { ok: res.ok && data.success === true, data: data };
            });
          });
      })
      .then(function (result) {
        if (result.ok) {
          setMsg(result.data.message || '确认消息已推送，请点消息里的链接完成订阅', 'ok');
          if (input) input.value = '';
        } else {
          setMsg(result.data.message || '订阅失败，请稍后再试', 'warn');
        }
      })
      .catch(function (err) {
        setMsg(err && err.message ? err.message : '网络不太顺畅，请稍后再试', 'warn');
      })
      .then(function () {
        if (btn) btn.disabled = false;
      });
  });
})();
