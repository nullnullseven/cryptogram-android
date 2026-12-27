package main

// #include <stdlib.h>
import "C"

import "sync"

var (
	lock sync.Mutex
	now  *door
)

func current() *door {
	lock.Lock()
	defer lock.Unlock()
	return now
}

func say(err error) *C.char {
	if err == nil {
		return C.CString("")
	}
	if e, ok := err.(confError); ok {
		return C.CString(e.Error())
	}
	return C.CString("server|")
}

// A mistake inside the engine must not take the whole app down with it.
func calm(out **C.char) {
	if recover() != nil {
		*out = C.CString("refused|")
	}
}

//export cgCheck
func cgCheck(text *C.char) (out *C.char) {
	defer calm(&out)
	return C.CString(check(C.GoString(text)))
}

//export cgOpen
func cgOpen(user, pass *C.char) C.int {
	d, err := open(C.GoString(user), C.GoString(pass))
	if err != nil {
		return 0
	}
	lock.Lock()
	old := now
	now = d
	lock.Unlock()
	if old != nil {
		go old.shut()
	}
	return C.int(d.port())
}

//export cgUp
func cgUp(text *C.char) (out *C.char) {
	defer calm(&out)
	if d := current(); d != nil {
		return say(d.up(C.GoString(text)))
	}
	return C.CString("server|")
}

//export cgRefresh
func cgRefresh() (out *C.char) {
	defer calm(&out)
	if d := current(); d != nil {
		return say(d.refresh())
	}
	return C.CString("server|")
}

//export cgAge
func cgAge() C.longlong {
	if d := current(); d != nil {
		return C.longlong(d.age())
	}
	return -1
}

//export cgShut
func cgShut() {
	lock.Lock()
	d := now
	now = nil
	lock.Unlock()
	if d != nil {
		go d.shut() // may wait for the network, the caller may not
	}
}

func main() {}
