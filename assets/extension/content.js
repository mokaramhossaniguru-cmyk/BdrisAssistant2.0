(function () {
  function isVisible(el) {
    if (!el || el.disabled) return false;
    var style = window.getComputedStyle(el);
    if (style.display === "none" || style.visibility === "hidden") return false;
    return !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length);
  }

  function setVal(el, val) {
    if (!el || val == null || val === "") return false;
    var tag = (el.tagName || "").toLowerCase();
    var str = String(val);
    el.focus();

    if (tag === "select") {
      var opts = el.options || [];
      var target = str.trim().toLowerCase();
      for (var i = 0; i < opts.length; i++) {
        var oVal = (opts[i].value || "").trim().toLowerCase();
        var oTxt = (opts[i].textContent || "").trim().toLowerCase();
        if (oVal === target || oTxt === target || oTxt.indexOf(target) !== -1) {
          el.value = opts[i].value;
          el.dispatchEvent(new Event("change", { bubbles: true }));
          return true;
        }
      }
      return false;
    }

    var proto = tag === "textarea"
      ? window.HTMLTextAreaElement.prototype
      : window.HTMLInputElement.prototype;
    var desc = Object.getOwnPropertyDescriptor(proto, "value");
    if (desc && desc.set) desc.set.call(el, str);
    else el.value = str;

    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
    el.dispatchEvent(new Event("blur", { bubbles: true }));
    return true;
  }

  function attachSavedDoc(map) {
    var doc = window.__bdrisDoc;
    window.__bdrisDoc = null;
    if (!doc || !doc.b64) return false;

    var fileInput = null;
    if (map && map.docFile) {
      try { fileInput = document.querySelector(map.docFile); } catch (e) {}
    }
    if (!fileInput) {
      var all = document.querySelectorAll('input[type="file"]');
      for (var i = 0; i < all.length; i++) {
        if (!all[i].disabled && isVisible(all[i])) {
          fileInput = all[i];
          break;
        }
      }
      if (!fileInput && all.length) fileInput = all[0];
    }
    if (!fileInput) return false;

    try {
      var bin = atob(doc.b64);
      var arr = new Uint8Array(bin.length);
      for (var j = 0; j < bin.length; j++) arr[j] = bin.charCodeAt(j);
      var file = new File([arr], doc.name || "document", { type: doc.type || "application/octet-stream" });
      var dt = new DataTransfer();
      dt.items.add(file);
      fileInput.files = dt.files;
      fileInput.dispatchEvent(new Event("input", { bubbles: true }));
      fileInput.dispatchEvent(new Event("change", { bubbles: true }));
      return true;
    } catch (e) {
      return false;
    }
  }

  function getLabelText(el) {
    var parts = [];
    if (el.id) {
      var lbl = document.querySelector('label[for="' + el.id.replace(/"/g, '\\"') + '"]');
      if (lbl) parts.push(lbl.textContent);
    }
    var parentLbl = el.closest("label");
    if (parentLbl) parts.push(parentLbl.textContent);
    var td = el.closest("td,div,section");
    if (td && td.previousElementSibling) parts.push(td.previousElementSibling.textContent);
    parts.push(el.getAttribute("placeholder") || "", el.getAttribute("aria-label") || "", el.name || "", el.id || "");
    return parts.join(" ").toLowerCase();
  }

  function findByKeywords(keywords) {
    var inputs = document.querySelectorAll("input:not([type=hidden]):not([type=submit]):not([type=button]):not([type=file]), textarea, select");
    for (var i = 0; i < inputs.length; i++) {
      var el = inputs[i];
      if (!isVisible(el)) continue;
      var txt = getLabelText(el), matched = true;
      for (var k = 0; k < keywords.length; k++) {
        if (txt.indexOf(keywords[k].toLowerCase()) === -1) { matched = false; break; }
      }
      if (matched) return el;
    }
    return null;
  }

  function cssSelector(el) {
    if (!el || el.nodeType !== 1) return "";
    if (el.id) return "#" + CSS.escape(el.id);
    if (el.name) {
      var byName = el.tagName.toLowerCase() + '[name="' + el.name.replace(/"/g, '\\"') + '"]';
      if (document.querySelectorAll(byName).length === 1) return byName;
    }
    var path = [], cur = el;
    while (cur && cur.nodeType === 1 && cur !== document.body) {
      var sel = cur.tagName.toLowerCase();
      var sibs = cur.parentNode ? cur.parentNode.children : [];
      var idx = 1;
      for (var i = 0; i < sibs.length; i++) {
        if (sibs[i] === cur) break;
        if (sibs[i].tagName === cur.tagName) idx++;
      }
      if (sibs.length > 1) sel += ":nth-of-type(" + idx + ")";
      path.unshift(sel);
      cur = cur.parentNode;
    }
    return path.join(" > ");
  }

  var FALLBACK_KEYWORDS = {
    personNameBn: [["নাম", "বাংলা"], ["name", "bn"], ["namebn"]],
    personNameEn: [["নাম", "ইংরেজি"], ["name", "en"], ["nameen"]],
    fatherNameBn: [["পিতার", "বাংলা"], ["father", "bn"], ["fatherbn"]],
    fatherNameEn: [["পিতার", "ইংরেজি"], ["father", "en"], ["fatheren"]],
    motherNameBn: [["মাতার", "বাংলা"], ["mother", "bn"], ["motherbn"]],
    motherNameEn: [["মাতার", "ইংরেজি"], ["mother", "en"], ["motheren"]],
    dob: [["জন্ম", "তারিখ"], ["birth", "date"], ["dob"]],
    villageBn: [["গ্রাম", "বাংলা"], ["village", "bn"], ["villagebn"]],
    villageEn: [["গ্রাম", "ইংরেজি"], ["village", "en"], ["villageen"]],
    postBn: [["ডাকঘর", "বাংলা"], ["post", "bn"], ["postofficebn"]],
    postEn: [["ডাকঘর", "ইংরেজি"], ["post", "en"], ["postofficeen"]]
  };

  var teachHandler = null;
  window.__lastTaught = null;

  function findElement(key, map) {
    if (map && map[key]) {
      try {
        var mapped = document.querySelector(map[key]);
        if (mapped) return mapped;
      } catch (e) {}
    }
    var groups = FALLBACK_KEYWORDS[key] || [];
    for (var i = 0; i < groups.length; i++) {
      var el = findByKeywords(groups[i]);
      if (el) return el;
    }
    return null;
  }

  window.__l = function (msg, _sender, sendResponse) {
    if (!msg || !msg.action) { sendResponse({ ok: false }); return; }

    if (msg.action === "fill") {
      var data = msg.data || {}, map = msg.map || {}, filled = 0;
      Object.keys(data).forEach(function (k) {
        if (!data[k]) return;
        var el = findElement(k, map);
        if (el && setVal(el, data[k])) filled++;
      });
      var docAttached = attachSavedDoc(map);
      sendResponse({ ok: true, filled: filled, docAttached: docAttached });
      return;
    }

    if (msg.action === "attachDoc") {
      var ok = attachSavedDoc(msg.map || {});
      sendResponse({ ok: ok });
      return;
    }

    if (msg.action === "teach") {
      if (teachHandler) document.removeEventListener("click", teachHandler, true);
      var targetKey = msg.key;
      teachHandler = function (ev) {
        var el = ev.target && ev.target.closest("input, textarea, select");
        if (!el) {
          var lbl = ev.target && ev.target.closest("label");
          if (lbl) el = lbl.control || lbl.querySelector("input, textarea, select");
        }
        if (!el) return;
        ev.preventDefault();
        ev.stopPropagation();
        document.removeEventListener("click", teachHandler, true);
        teachHandler = null;
        window.__lastTaught = { key: targetKey, selector: cssSelector(el) };
        el.style.outline = "3px solid #00845f";
        setTimeout(function () { el.style.outline = ""; }, 1500);
      };
      document.addEventListener("click", teachHandler, true);
      sendResponse({ ok: true, armed: true });
      return;
    }

    if (msg.action === "getTaught") {
      var t = window.__lastTaught;
      window.__lastTaught = null;
      sendResponse({ ok: true, taught: t });
      return;
    }

    sendResponse({ ok: false });
  };
})();
