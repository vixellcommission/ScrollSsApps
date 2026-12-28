const $ = (id) => document.getElementById(id);
let captureCount = 0;
let sessionActive = false;
let toastTimer;

function toast(message) {
  const el = $('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 3000);
}
function setStatus(title, message, active = sessionActive) {
  $('statusTitle').textContent = title;
  $('statusMessage').textContent = message;
  $('statusIndicator').classList.toggle('active', active);
  $('startButton').disabled = active;
  $('startButton').style.opacity = active ? '.55' : '1';
}
function setCount(count) {
  captureCount = count;
  $('captureCount').textContent = String(count);
  $('progressFill').style.width = `${Math.min(count * 8, 100)}%`;
}
function startSession() {
  if (!window.ScrollCap) return toast('Buka aplikasi melalui ScrollCap di Android.');
  setStatus('Menyiapkan izin…', 'Ikuti permintaan izin Android yang muncul.', false);
  window.ScrollCap.beginCapture();
}
function showFloating() {
  if (!window.ScrollCap) return toast('Fitur ini hanya tersedia di aplikasi Android.');
  window.ScrollCap.showFloatingButton();
  toast('Meminta tombol melayang ditampilkan.');
}
function finishSession() {
  if (!window.ScrollCap) return toast('Fitur ini hanya tersedia di aplikasi Android.');
  setStatus('Menggabungkan gambar…', 'Jangan tutup aplikasi sampai proses penyimpanan selesai.', false);
  window.ScrollCap.finishCapture();
}
function clearSession() {
  if (!window.ScrollCap) return;
  window.ScrollCap.clearCaptures();
}

window.nativeEvent = function (data) {
  if (!data) return;
  if (typeof data.count === 'number') setCount(data.count);
  switch (data.event) {
    case 'ready':
      setStatus('Belum dimulai', data.message, false);
      break;
    case 'started':
      sessionActive = true;
      setStatus('Perekaman aktif', data.message, true);
      toast('Sesi aktif. Sekarang buka aplikasi chat.');
      break;
    case 'capturing':
      setStatus('Mengambil layar…', data.message, true);
      break;
    case 'captured':
      sessionActive = true;
      setStatus('Perekaman aktif', data.message, true);
      toast(data.message);
      break;
    case 'stitching':
      setStatus('Sedang menggabungkan', data.message, false);
      break;
    case 'finished':
      sessionActive = false;
      setStatus('Berhasil disimpan', data.message, false);
      setCount(0);
      toast('Selesai! Cek Galeri → Pictures → ScrollCap.');
      break;
    case 'cleared':
      setCount(0);
      setStatus(sessionActive ? 'Perekaman aktif' : 'Belum dimulai', data.message, sessionActive);
      toast(data.message);
      break;
    case 'permission':
    case 'cancelled':
    case 'error':
      setStatus('Perlu tindakan', data.message, sessionActive);
      toast(data.message);
      break;
    case 'stopped':
      sessionActive = false;
      setStatus('Sesi dihentikan', data.message, false);
      break;
  }
};
