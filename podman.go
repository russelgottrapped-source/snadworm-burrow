package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"time"
)

// The Podman page runs the podman program of this device. On Windows that can be the one inside WSL.

var (
	containerRule = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,100}$`)
	imageRule     = regexp.MustCompile(`^[a-z0-9][a-zA-Z0-9._/:@-]{0,250}$`)
)

// Container is one line on the Podman page, or a new one to add.
type Container struct {
	Name   string `json:"name"`
	Image  string `json:"image"`
	State  string `json:"state"`
	Status string `json:"status"`
	Port   int    `json:"port"`   // on this device
	Inside int    `json:"inside"` // in the container
}

func runProgram(ctx context.Context, words ...string) (out, bad string, err error) {
	cmd := exec.CommandContext(ctx, words[0], words[1:]...)
	hide(cmd)
	cmd.Env = append(os.Environ(), "WSL_UTF8=1")
	var o, b bytes.Buffer
	cmd.Stdout, cmd.Stderr = &o, &b
	err = cmd.Run()
	bad = readComplaints(b.String())
	if err != nil {
		err = fmt.Errorf("%s (%w)", mainComplaint(bad), err)
	}
	return o.String(), bad, err
}

// readComplaints leaves out what WSL says about its own settings.
func readComplaints(bad string) string {
	lines := strings.Split(strings.ReplaceAll(bad, "\x00", ""), "\n")
	return strings.TrimSpace(strings.Join(slices.DeleteFunc(lines, func(l string) bool { return strings.HasPrefix(l, "wsl: ") }), "\n"))
}

// mainComplaint is the line that says what went wrong. Podman can put warnings around it.
func mainComplaint(bad string) string {
	lines := strings.Split(bad, "\n")
	for _, l := range slices.Backward(lines) {
		if strings.HasPrefix(l, "Error") {
			return strings.TrimSpace(l)
		}
	}
	return strings.TrimSpace(lines[len(lines)-1])
}

// findPodman returns the words to start podman with. Looking for it can wake up WSL, so only the Podman page does this.
func (w *Worm) findPodman(ctx context.Context) ([]string, error) {
	w.mu.Lock()
	known := w.podman
	w.mu.Unlock()
	if known != nil {
		return known, nil
	}
	if _, err := exec.LookPath("podman"); err == nil {
		known = []string{"podman"}
	} else if runtime.GOOS == "windows" {
		list, _, _ := runProgram(ctx, "wsl", "-l", "-q")
		for _, name := range strings.Fields(list) {
			if strings.HasPrefix(name, "docker-desktop") {
				continue
			}
			if _, _, err := runProgram(ctx, "wsl", "-d", name, "-e", "podman", "--version"); err == nil {
				known = []string{"wsl", "-d", name, "-e", "podman"}
				break
			}
		}
	}
	if known == nil {
		return nil, Problem("No ships in this harbor. Podman is not installed on this device.")
	}
	w.mu.Lock()
	w.podman = known
	w.mu.Unlock()
	return known, nil
}

func (w *Worm) containers(ctx context.Context, op string, c Container) (any, error) {
	ctx, cancel := context.WithTimeout(ctx, 9*time.Minute) // adding one can download a lot
	defer cancel()
	podman, err := w.findPodman(ctx)
	if err != nil {
		return nil, err
	}
	run := func(words ...string) (string, string, error) {
		out, bad, err := runProgram(ctx, append(append([]string{}, podman...), words...)...)
		if err != nil {
			err = Problem("Podman refused the cargo. Details: " + err.Error())
		}
		return out, bad, err
	}
	if op != "list" && !containerRule.MatchString(c.Name) {
		return nil, Problem("That name won't survive the desert. Use letters, numbers and hyphens, such as my-app.")
	}
	switch op {
	case "list":
		out, _, err := run("ps", "-a", "--format", "json")
		if err != nil {
			return nil, err
		}
		list, err := readContainers(out)
		return map[string]any{"containers": list}, err
	case "start", "stop":
		_, _, err := run(op, c.Name)
		return nil, err
	case "remove": // podman refuses while it runs, and leaves its volumes alone
		_, _, err := run("rm", c.Name)
		return nil, err
	case "logs":
		out, bad, err := run("logs", "--tail", "200", c.Name)
		if bad != "" { // programs often write everything there
			out = strings.TrimSpace(out + "\n--- error log ---\n" + bad)
		}
		if out == "" {
			out = "Nothing in the log yet."
		}
		return map[string]string{"text": out}, err
	case "add":
		if !imageRule.MatchString(c.Image) {
			return nil, Problem("That map leads nowhere. An image looks like docker.io/library/nginx:latest.")
		}
		words := []string{"run", "-d", "--restart", "unless-stopped", "--name", c.Name}
		if c.Port != 0 || c.Inside != 0 {
			if !portAllowed(c.Port) || c.Inside < 1 || c.Inside > 65535 {
				return nil, Problem("No tunnel leads there. Use port numbers from 1 to 65535, and none of Burrow's own.")
			}
			// Only this device can reach it. Others get in through a service, with permission.
			words = append(words, "-p", fmt.Sprintf("127.0.0.1:%d:%d", c.Port, c.Inside))
		}
		_, _, err := run(append(words, c.Image)...)
		return nil, err
	}
	return nil, errors.New("unknown podman job")
}

func readContainers(out string) ([]Container, error) {
	var raw []struct {
		Names                []string
		Image, State, Status string
		Ports                []struct {
			Host   int `json:"host_port"`
			Inside int `json:"container_port"`
		}
	}
	list := []Container{}
	if strings.TrimSpace(out) == "" {
		return list, nil
	}
	if err := json.Unmarshal([]byte(out), &raw); err != nil {
		return nil, Problem("Podman speaks in tongues. Burrow can't read its list. Details: " + err.Error())
	}
	for _, r := range raw {
		c := Container{Image: r.Image, State: r.State, Status: r.Status}
		if len(r.Names) > 0 {
			c.Name = r.Names[0]
		}
		if len(r.Ports) > 0 {
			c.Port, c.Inside = r.Ports[0].Host, r.Ports[0].Inside
		}
		list = append(list, c)
	}
	return list, nil
}
