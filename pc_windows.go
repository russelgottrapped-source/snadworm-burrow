package main

import (
	"context"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

var (
	logonUser  = syscall.NewLazyDLL("advapi32.dll").NewProc("LogonUserW")
	messageBox = syscall.NewLazyDLL("user32.dll").NewProc("MessageBoxW")
	makeWindow = syscall.NewLazyDLL("user32.dll").NewProc("CreateWindowExW")
	endWindow  = syscall.NewLazyDLL("user32.dll").NewProc("DestroyWindow")
	loadIcon   = syscall.NewLazyDLL("user32.dll").NewProc("LoadIconW")
	trayIcon   = syscall.NewLazyDLL("shell32.dll").NewProc("Shell_NotifyIconW")
	setOption  = syscall.NewLazyDLL("wininet.dll").NewProc("InternetSetOptionW")
	memStatus  = syscall.NewLazyDLL("kernel32.dll").NewProc("GlobalMemoryStatusEx")
	diskSpace  = syscall.NewLazyDLL("kernel32.dll").NewProc("GetDiskFreeSpaceExW")
)

// sysMem reports used and total physical memory, for the Health page. Zeroes mean it couldn't be read.
func sysMem() (used, all uint64) {
	var m struct {
		length, load                                                       uint32
		total, avail, totalPage, availPage, totalVirt, availVirt, availExt uint64
	}
	m.length = uint32(unsafe.Sizeof(m))
	if ok, _, _ := memStatus.Call(uintptr(unsafe.Pointer(&m))); ok == 0 {
		return 0, 0
	}
	return m.total - m.avail, m.total
}

// sysDisk reports used and total bytes of the drive that holds dir.
func sysDisk(dir string) (used, all uint64) {
	p, err := syscall.UTF16PtrFromString(dir)
	if err != nil {
		return 0, 0
	}
	var free, total, totalFree uint64
	if ok, _, _ := diskSpace.Call(uintptr(unsafe.Pointer(p)), uintptr(unsafe.Pointer(&free)), uintptr(unsafe.Pointer(&total)), uintptr(unsafe.Pointer(&totalFree))); ok == 0 {
		return 0, 0
	}
	return total - totalFree, total
}

// checkPassword lets Windows check the password of the account that runs Burrow. It is never saved or logged.
func checkPassword(password string) (bool, error) {
	me, err := syscall.OpenCurrentProcessToken()
	if err != nil {
		return false, err
	}
	defer me.Close()
	user, err := me.GetTokenUser()
	if err != nil {
		return false, err
	}
	name, domain, _, err := user.User.Sid.LookupAccount("")
	if err != nil {
		return false, err
	}
	n, err1 := syscall.UTF16PtrFromString(name)
	d, err2 := syscall.UTF16PtrFromString(domain)
	p, err3 := syscall.UTF16PtrFromString(password)
	if errors.Join(err1, err2, err3) != nil {
		return false, nil // a password can't contain a zero character
	}
	const network, standard = 3, 0 // a network sign-in leaves no copy of the password in Windows
	var token syscall.Token
	ok, _, why := logonUser.Call(uintptr(unsafe.Pointer(n)), uintptr(unsafe.Pointer(d)), uintptr(unsafe.Pointer(p)),
		network, standard, uintptr(unsafe.Pointer(&token)))
	if ok != 0 {
		token.Close()
		return true, nil
	}
	switch why {
	case syscall.Errno(1326):
		return false, nil
	case syscall.Errno(1327):
		return false, Problem("The gate has no lock. Windows only allows this for accounts with a password, so set one first.")
	case syscall.Errno(1909):
		return false, Problem("The shield wall is up. Windows locked this account after too many wrong passwords. Wait 10 minutes.")
	}
	return false, Problem("Windows would not check the password: " + why.Error())
}

// openWindow shows the page as an app window. Browsers built on Chromium can do that; any other opens a tab.
func openWindow(url string) error {
	if err := appWindow("--app=" + url); err == nil {
		return nil
	}
	return exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
}

// appWindow starts a browser that is built on Chromium.
func appWindow(args ...string) error {
	for _, root := range []string{os.Getenv("ProgramFiles"), os.Getenv("ProgramFiles(x86)"), os.Getenv("LOCALAPPDATA")} {
		for _, app := range []string{`Microsoft\Edge\Application\msedge.exe`, `Google\Chrome\Application\chrome.exe`,
			`BraveSoftware\Brave-Browser\Application\brave.exe`} {
			if path := filepath.Join(root, app); root != "" {
				if _, err := os.Stat(path); err == nil {
					return exec.Command(path, args...).Start()
				}
			}
		}
	}
	return Problem("No ornithopter to ride. Opening a service needs Edge, Chrome or Brave on this PC.")
}

// complain shows an error even when there is no text window to print it in.
func complain(text string) {
	t, _ := syscall.UTF16PtrFromString(text)
	title, _ := syscall.UTF16PtrFromString("Burrow")
	messageBox.Call(0, uintptr(unsafe.Pointer(t)), uintptr(unsafe.Pointer(title)), 0x10)
}

func prepare() {}

// hide keeps a helper program from flashing a text window on the screen.
func hide(cmd *exec.Cmd) {
	const noWindow = 0x08000000
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: noWindow}
}

func helper(words ...string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute) // Windows may be asking the owner something
	defer cancel()
	_, _, err := runProgram(ctx, words...)
	return err
}

// notify shows a Windows notification.
func notify(text string) {
	go func() {
		runtime.LockOSThread() // the window belongs to this thread
		defer runtime.UnlockOSThread()
		kind, _ := syscall.UTF16PtrFromString("STATIC")
		messageOnly := ^uintptr(2) // -3
		window, _, _ := makeWindow.Call(0, uintptr(unsafe.Pointer(kind)), 0, 0, 0, 0, 0, 0, messageOnly, 0, 0, 0)
		if window == 0 {
			return
		}
		defer endWindow.Call(window)
		icon, _, _ := loadIcon.Call(0, 32512)
		n := struct {
			size             uint32
			window           uintptr
			id, parts, event uint32
			icon             uintptr
			tip              [128]uint16
			state, mask      uint32
			text             [256]uint16
			version          uint32
			title            [64]uint16
			look             uint32
			guid             [16]byte
			large            uintptr
		}{window: window, id: 1, parts: 2 | 4 | 16, icon: icon} // with an icon, a tip and a notification
		n.size = uint32(unsafe.Sizeof(n))
		put := func(to []uint16, s string) {
			u, _ := syscall.UTF16FromString(strings.ReplaceAll(s, "\x00", ""))
			copy(to[:len(to)-1], u)
		}
		put(n.tip[:], "Burrow")
		put(n.title[:], "Burrow")
		put(n.text[:], text)
		if ok, _, _ := trayIcon.Call(0, uintptr(unsafe.Pointer(&n))); ok != 0 {
			time.Sleep(15 * time.Second)
			trayIcon.Call(2, uintptr(unsafe.Pointer(&n)))
		}
	}()
}

// ---------- Windows settings, only for this account ----------

const (
	runKey     = `Software\Microsoft\Windows\CurrentVersion\Run`
	proxyKey   = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`
	programKey = `Software\Microsoft\Windows\CurrentVersion\Uninstall\Burrow`
)

func readReg(key, name string) (kind uint32, data []byte) {
	k, err1 := syscall.UTF16PtrFromString(key)
	n, err2 := syscall.UTF16PtrFromString(name)
	var h syscall.Handle
	if errors.Join(err1, err2) != nil || syscall.RegOpenKeyEx(syscall.HKEY_CURRENT_USER, k, 0, syscall.KEY_READ, &h) != nil {
		return 0, nil
	}
	defer syscall.RegCloseKey(h)
	data = make([]byte, 4096)
	size := uint32(len(data))
	if syscall.RegQueryValueEx(h, n, nil, &kind, &data[0], &size) != nil {
		return 0, nil
	}
	return kind, data[:size]
}

func regText(key, name string) string {
	kind, data := readReg(key, name)
	if kind != syscall.REG_SZ || len(data) < 2 {
		return ""
	}
	return syscall.UTF16ToString(unsafe.Slice((*uint16)(unsafe.Pointer(&data[0])), len(data)/2))
}

func setReg(key, name, kind, value string) error {
	return helper("reg", "add", `HKCU\`+key, "/v", name, "/t", kind, "/d", value, "/f")
}

func dropReg(key, name string) error {
	if kind, _ := readReg(key, name); kind == 0 {
		return nil
	}
	return helper("reg", "delete", `HKCU\`+key, "/v", name, "/f")
}

func startsUp() bool { return regText(runKey, "Burrow") != "" }

func setStartup(on bool) error {
	self, err := os.Executable()
	if err != nil {
		return err
	}
	return startWith(self, on)
}

func startWith(app string, on bool) error {
	if !on {
		return dropReg(runKey, "Burrow")
	}
	return setReg(runKey, "Burrow", "REG_SZ", `"`+app+`" -window=false`)
}

// setPAC tells Windows, and so most browsers, which addresses belong to Burrow. "" undoes that.
func setPAC(url string) error {
	now := regText(proxyKey, "AutoConfigURL")
	ours := strings.HasSuffix(now, "/burrow.pac")
	if url == "" {
		if !ours {
			return nil
		}
		if err := dropReg(proxyKey, "AutoConfigURL"); err != nil {
			return err
		}
	} else {
		_, on := readReg(proxyKey, "ProxyEnable")
		if now != "" && !ours || len(on) > 0 && on[0] != 0 {
			return Problem("Another guide leads this caravan. Windows already uses a proxy, so Burrow leaves that alone. Use the Open buttons instead.")
		}
		if err := setReg(proxyKey, "AutoConfigURL", "REG_SZ", url); err != nil {
			return err
		}
	}
	setOption.Call(0, 39, 0, 0) // tell running programs that it changed
	setOption.Call(0, 37, 0, 0)
	return nil
}

// trust makes Windows show the owner a question, which Burrow can't answer for them.
func trust(file string) error {
	if helper("certutil", "-user", "-addstore", "Root", file) != nil {
		return Problem("The seal was not accepted. Windows did not add Burrow's certificate. Try again and choose Yes when Windows asks.")
	}
	return nil
}

func distrust(thumb string) error {
	if helper("certutil", "-user", "-verifystore", "Root", thumb) != nil {
		return nil // the owner removed it already
	}
	if helper("certutil", "-user", "-delstore", "Root", thumb) != nil {
		return Problem("The seal still holds. Windows did not remove Burrow's certificate. Try again and choose Yes when Windows asks.")
	}
	return nil
}

// ---------- installing ----------

func programFolder() string { return filepath.Join(os.Getenv("LOCALAPPDATA"), "Programs", "Burrow") }

func shortcutFile() string {
	return filepath.Join(os.Getenv("APPDATA"), "Microsoft", "Windows", "Start Menu", "Programs", "Burrow.lnk")
}

// install puts Burrow in this account's own programs, in the Start menu, and starts it with Windows.
func install() (string, error) {
	self, err := os.Executable()
	if err != nil {
		return "", err
	}
	app := filepath.Join(programFolder(), "burrow.exe")
	if err := os.MkdirAll(filepath.Dir(app), 0o755); err != nil {
		return "", err
	}
	if !strings.EqualFold(self, app) {
		if err := copyProgram(self, app); err != nil {
			return "", Problem("The worm is still awake. Stop Burrow under Settings first, then install again. Details: " + err.Error())
		}
	}
	quote := func(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }
	err = errors.Join(startWith(app, true),
		helper("powershell", "-NoProfile", "-Command", "$s=(New-Object -ComObject WScript.Shell).CreateShortcut("+quote(shortcutFile())+"); $s.TargetPath="+quote(app)+"; $s.Save()"),
		setReg(programKey, "DisplayName", "REG_SZ", "SnadWorm Burrow"),
		setReg(programKey, "UninstallString", "REG_SZ", `"`+app+`" -uninstall`),
		setReg(programKey, "NoModify", "REG_DWORD", "1"), setReg(programKey, "NoRepair", "REG_DWORD", "1"))
	if err != nil {
		return "", err
	}
	return "Burrow is installed, and starts with Windows.", exec.Command(app).Start()
}

func copyProgram(self, app string) error {
	from, err := os.Open(self)
	if err != nil {
		return err
	}
	defer from.Close()
	to, err := os.Create(app + ".new")
	if err != nil {
		return err
	}
	_, err = io.Copy(to, from)
	if err = errors.Join(err, to.Close()); err != nil {
		return err
	}
	return os.Rename(app+".new", app)
}

func uninstall() (string, error) {
	if isBurrow("127.0.0.1:47880") {
		return "", Problem("The worm is still awake. Stop Burrow under Settings first, then remove it.")
	}
	base, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	dir := filepath.Join(base, "Burrow")
	if _, err := os.Stat(filepath.Join(dir, "settings.json")); err == nil {
		store, err := openStore(dir, "")
		if err != nil {
			return "", err
		}
		if err := (&Worm{store: store}).setBrowsers(false); err != nil {
			return "", err
		}
	}
	if err := errors.Join(startWith("", false), setPAC("")); err != nil {
		return "", err
	}
	if readsKey := regText(programKey, "DisplayName"); readsKey != "" {
		if err := helper("reg", "delete", `HKCU\`+programKey, "/f"); err != nil {
			return "", err
		}
	}
	os.Remove(shortcutFile())
	text := "Burrow is removed. Your network and settings are still in " + dir + "."
	t, _ := syscall.UTF16PtrFromString(text)
	title, _ := syscall.UTF16PtrFromString("Burrow")
	messageBox.Call(0, uintptr(unsafe.Pointer(t)), uintptr(unsafe.Pointer(title)), 0x40)
	// A program can't delete itself while it runs, so Windows does it a moment later. Only the program, no folder tree.
	app := filepath.Join(programFolder(), "burrow.exe")
	cmd := exec.Command("cmd")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000,
		CmdLine: `cmd /c ping -n 3 127.0.0.1 >nul & del "` + app + `" & rmdir "` + programFolder() + `"`}
	return text, cmd.Start()
}
