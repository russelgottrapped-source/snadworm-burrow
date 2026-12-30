//go:build !windows

package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
)

// sysMem reports used and total physical memory from /proc/meminfo. Zeroes (e.g. on a Mac) hide the card.
func sysMem() (used, all uint64) {
	data, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0, 0
	}
	var total, avail uint64
	for _, line := range strings.Split(string(data), "\n") {
		f := strings.Fields(line)
		if len(f) < 2 {
			continue
		}
		var v uint64
		fmt.Sscan(f[1], &v)
		switch f[0] {
		case "MemTotal:":
			total = v * 1024 // the file is in kB
		case "MemAvailable:":
			avail = v * 1024
		}
	}
	if total == 0 {
		return 0, 0
	}
	return total - avail, total
}

// sysDisk reports used and total bytes of the filesystem that holds dir.
func sysDisk(dir string) (used, all uint64) {
	var st syscall.Statfs_t
	if syscall.Statfs(dir, &st) != nil {
		return 0, 0
	}
	all = st.Blocks * uint64(st.Bsize)
	return all - st.Bfree*uint64(st.Bsize), all
}

// phoneKey is what the Android app signs in with. It makes a new one every time it starts Burrow.
var phoneKey string

func prepare() {
	phoneKey = os.Getenv("BURROW_KEY")
	os.Unsetenv("BURROW_KEY")
	if runtime.GOOS == "android" { // Android keeps its DNS settings where only Android apps can see them
		net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, kind, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, kind, "9.9.9.9:53")
		}}
	}
}

func hide(*exec.Cmd) {}

// checkPassword lets the system check the login of this device's owner. It is never saved or logged.
func checkPassword(password string) (bool, error) {
	if runtime.GOOS == "android" {
		return phoneKey != "" && subtle.ConstantTimeCompare([]byte(password), []byte(phoneKey)) == 1, nil
	}
	if password == "" || strings.ContainsAny(password, "\n\x00") {
		return false, nil
	}
	ok, err := systemLogin(password)
	if !ok || err != nil {
		return false, err
	}
	// Some accounts, and the administrator, get in with anything. Then the password proves nothing.
	if open, _ := systemLogin(rand.Text()); open {
		return false, Problem("The gate has no lock. This system lets the account in with any password, so Burrow can't use it. Start Burrow as a normal user with a password.")
	}
	return true, nil
}

func systemLogin(password string) (bool, error) {
	name := loginName
	if name == "" {
		me, err := user.Current()
		if err != nil {
			return false, err
		}
		name = me.Username
	}
	cmd := exec.Command("su", name, "-c", "true")
	if runtime.GOOS == "darwin" { // there, su only reads from a terminal
		cmd = exec.Command("sudo", "-k", "-S", "-v")
	}
	cmd.Stdin = strings.NewReader(password + "\n")
	err := cmd.Run()
	var refused *exec.ExitError
	if err != nil && !errors.As(err, &refused) {
		return false, Problem("This desert has no gate. The system can't check passwords for Burrow. Details: " + err.Error())
	}
	return err == nil, nil
}

func start(words ...string) error {
	cmd := exec.Command(words[0], words[1:]...)
	err := cmd.Start()
	if err == nil {
		go cmd.Wait()
	}
	return err
}

func openWindow(url string) error {
	if appWindow("--app="+url) == nil {
		return nil
	}
	if runtime.GOOS == "darwin" {
		return start("open", url)
	}
	return start("xdg-open", url)
}

// appWindow starts a browser that is built on Chromium.
func appWindow(args ...string) error {
	for _, app := range []string{"Google Chrome", "Brave Browser", "Microsoft Edge", "Chromium"} {
		if _, err := os.Stat("/Applications/" + app + ".app"); err == nil {
			return start(append([]string{"open", "-na", app, "--args"}, args...)...)
		}
	}
	for _, app := range []string{"chromium", "chromium-browser", "google-chrome", "brave-browser", "microsoft-edge"} {
		if _, err := exec.LookPath(app); err == nil {
			return start(append([]string{app}, args...)...)
		}
	}
	return Problem("No ornithopter to ride. Opening a service needs Chromium, Chrome, Brave or Edge on this device.")
}

func complain(string) {} // it is also printed

func notify(text string) {
	switch runtime.GOOS {
	case "android": // the app reads this line and shows it
		fmt.Println("ALERT\t" + strings.ReplaceAll(text, "\n", " "))
	case "darwin": // the text goes in as an argument, never as a script
		start("osascript", "-e", "on run a", "-e", `display notification (item 1 of a) with title "Burrow"`, "-e", "end run", text)
	default:
		start("notify-send", "--app-name=Burrow", "--", "Burrow", text)
	}
}

func setPAC(url string) error {
	if url == "" {
		return nil
	}
	return Problem("The map has to be drawn by hand here. In your browser or system proxy settings, use the automatic address " + url +
		" and trust burrow-ca.crt from Burrow's settings folder.")
}
func trust(string) error    { return nil }
func distrust(string) error { return nil }

// ---------- installing ----------

const (
	unitFile = "/etc/systemd/system/burrow.service"
	linuxApp = "/usr/local/bin/burrow"
)

func startupFile() string {
	home, _ := os.UserHomeDir()
	if runtime.GOOS == "darwin" {
		return filepath.Join(home, "Library", "LaunchAgents", "snadworm.burrow.plist")
	}
	return filepath.Join(home, ".config", "autostart", "burrow.desktop")
}

func startsUp() bool {
	_, own := os.Stat(startupFile())
	_, system := os.Stat(unitFile)
	return own == nil || system == nil
}

func setStartup(on bool) error {
	self, err := os.Executable()
	if err != nil {
		return err
	}
	return startWith(self, on)
}

func startWith(app string, on bool) error {
	if _, err := os.Stat(unitFile); err == nil {
		return Problem("The sun rises without your help. Linux starts Burrow as a service. To undo that, run: sudo burrow -uninstall")
	}
	file := startupFile()
	if !on {
		if err := os.Remove(file); !errors.Is(err, os.ErrNotExist) {
			return err
		}
		return nil
	}
	if strings.ContainsAny(app, "<>&\"\\\n%") {
		return Problem("That path has signs the desert can't read. Move Burrow to a folder with a simpler name.")
	}
	text := "[Desktop Entry]\nType=Application\nName=Burrow\nExec=\"" + app + "\" -window=false\n"
	if runtime.GOOS == "darwin" {
		text = `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>Label</key><string>snadworm.burrow</string><key>RunAtLoad</key><true/>
<key>ProgramArguments</key><array><string>` + app + `</string><string>-window=false</string></array></dict></plist>
`
	}
	if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
		return err
	}
	return os.WriteFile(file, []byte(text), 0o644)
}

func system(words ...string) error {
	out, err := exec.Command(words[0], words[1:]...).CombinedOutput()
	if err != nil {
		return fmt.Errorf("%s: %s (%w)", strings.Join(words, " "), strings.TrimSpace(string(out)), err)
	}
	return nil
}

func copyProgram(to string) error {
	self, err := os.Executable()
	if err != nil || self == to {
		return err
	}
	from, err := os.Open(self)
	if err != nil {
		return err
	}
	defer from.Close()
	draft, err := os.OpenFile(to+".new", os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
	if err != nil {
		return err
	}
	_, err = io.Copy(draft, from)
	if err = errors.Join(err, draft.Close()); err != nil {
		return err
	}
	return os.Rename(to+".new", to) // works while the old one still runs
}

// install makes Burrow start with the computer: as a service with its own limited account on Linux, and for the
// person who is signed in on a Mac.
func install() (string, error) {
	if runtime.GOOS == "darwin" {
		home, _ := os.UserHomeDir()
		app := filepath.Join(home, "Library", "Application Support", "Burrow", "burrow")
		if err := os.MkdirAll(filepath.Dir(app), 0o700); err != nil {
			return "", err
		}
		if err := errors.Join(copyProgram(app), startWith(app, true)); err != nil {
			return "", err
		}
		return "Burrow is installed and starts when you sign in.", start(app)
	}
	who := loginName
	if who == "" {
		who = os.Getenv("SUDO_USER")
	}
	if os.Geteuid() != 0 || who == "" || who == "root" {
		return "", Problem("Only the Fremen may plant this one. Run it as: sudo ./burrow -install -login YOUR-NAME")
	}
	if _, err := user.Lookup(who); err != nil || strings.ContainsAny(who, " \n%\"\\") {
		return "", Problem("Nobody in the sietch has that name. Use the name you sign in to Linux with.")
	}
	account, folder := "burrow", "/var/lib/burrow"
	if asLogin {
		account = who
	} else if _, err := user.Lookup(account); err != nil {
		if err := system("useradd", "--system", "--home-dir", folder, "--shell", "/usr/sbin/nologin", account); err != nil {
			return "", err
		}
	}
	unit := `[Unit]
Description=SnadWorm Burrow
After=network-online.target
Wants=network-online.target

[Service]
User=` + account + `
ExecStart=` + linuxApp + ` -window=false -data ` + folder + ` -inbox ` + folder + `/files -login ` + who + `
AmbientCapabilities=CAP_NET_BIND_SERVICE
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
`
	if err := errors.Join(copyProgram(linuxApp), os.MkdirAll(folder, 0o700)); err != nil {
		return "", err
	}
	if err := errors.Join(system("chown", "-R", account+":", folder), os.WriteFile(unitFile, []byte(unit), 0o644)); err != nil {
		return "", err
	}
	for _, words := range [][]string{{"daemon-reload"}, {"enable", "burrow"}, {"restart", "burrow"}} {
		if err := system(append([]string{"systemctl"}, words...)...); err != nil {
			return "", err
		}
	}
	time.Sleep(time.Second)
	if err := system("systemctl", "is-active", "burrow"); err != nil {
		return "", Problem("The thumper fell silent. Burrow is installed but did not start. See: journalctl -u burrow")
	}
	return fmt.Sprintf("Burrow runs and starts with this computer. Open its page at http://127.0.0.1:%d with the password of %s.\n"+
		"From another PC, run this first: ssh -L %d:127.0.0.1:%d %s@THIS-COMPUTER and then open http://127.0.0.1:%d there.",
		pagePort, who, pagePort+100, pagePort, who, pagePort+100), nil
}

func uninstall() (string, error) {
	if runtime.GOOS == "darwin" {
		return "Burrow no longer starts by itself. Your settings are kept.", startWith("", false)
	}
	if os.Geteuid() != 0 {
		return "", Problem("Only the Fremen may dig this one up. Run it as: sudo burrow -uninstall")
	}
	if _, err := os.Stat(unitFile); err != nil {
		return "", Problem("Nothing but sand here. Burrow is not installed as a service.")
	}
	if err := system("systemctl", "disable", "--now", "burrow"); err != nil {
		return "", err
	}
	if err := errors.Join(os.Remove(unitFile), os.Remove(linuxApp), system("systemctl", "daemon-reload")); err != nil {
		return "", err
	}
	return "Burrow is removed. Its settings are still in /var/lib/burrow.", nil
}
