// The bridge between the tunnel and Java. See Tunnel.java. Java fetches the requests; nothing in here calls into Java by
// itself.
package main

/*
#include <jni.h>
#include <stdlib.h>
static jstring toJava(JNIEnv *env, const char *text) { return (*env)->NewStringUTF(env, text); }
static const char *open(JNIEnv *env, jstring text) { return (*env)->GetStringUTFChars(env, text, 0); }
static void done(JNIEnv *env, jstring text, const char *chars) { (*env)->ReleaseStringUTFChars(env, text, chars); }
static jbyteArray newBytes(JNIEnv *env, const void *data, jsize length) {
	if (!data) return 0;
	jbyteArray array = (*env)->NewByteArray(env, length);
	if (array) (*env)->SetByteArrayRegion(env, array, 0, length, data);
	return array;
}
static jsize size(JNIEnv *env, jbyteArray array) { return (*env)->GetArrayLength(env, array); }
static void copy(JNIEnv *env, jbyteArray array, void *data, jsize length) { (*env)->GetByteArrayRegion(env, array, 0, length, data); }
*/
import "C"

import (
	"unsafe"

	"phonetunnel/tunnel"
)

func text(env *C.JNIEnv, value C.jstring) string {
	chars := C.open(env, value)
	defer C.done(env, value, chars)
	return C.GoString(chars)
}

func truth(value bool) C.jboolean {
	if value {
		return C.JNI_TRUE
	}
	return C.JNI_FALSE
}

//export Java_dev_aiphonecaller_Tunnel_start
func Java_dev_aiphonecaller_Tunnel_start(env *C.JNIEnv, class C.jclass, dir, hostname C.jstring) C.jboolean {
	return truth(tunnel.Start(text(env, dir), text(env, hostname)))
}

//export Java_dev_aiphonecaller_Tunnel_stop
func Java_dev_aiphonecaller_Tunnel_stop(env *C.JNIEnv, class C.jclass) C.jboolean {
	return truth(tunnel.Stop())
}

//export Java_dev_aiphonecaller_Tunnel_status
func Java_dev_aiphonecaller_Tunnel_status(env *C.JNIEnv, class C.jclass) C.jstring {
	chars := C.CString(tunnel.Status())
	defer C.free(unsafe.Pointer(chars))
	return C.toJava(env, chars)
}

//export Java_dev_aiphonecaller_Tunnel_networkChanged
func Java_dev_aiphonecaller_Tunnel_networkChanged(env *C.JNIEnv, class C.jclass) {
	tunnel.NetworkChanged()
}

//export Java_dev_aiphonecaller_Tunnel_next
func Java_dev_aiphonecaller_Tunnel_next(env *C.JNIEnv, class C.jclass) C.jbyteArray {
	request := tunnel.Next() // JSON or nothing, so never empty
	return C.newBytes(env, unsafe.Pointer(unsafe.SliceData(request)), C.jsize(len(request)))
}

//export Java_dev_aiphonecaller_Tunnel_reply
func Java_dev_aiphonecaller_Tunnel_reply(env *C.JNIEnv, class C.jclass, ticket C.jlong, answer C.jbyteArray) {
	bytes := make([]byte, int(C.size(env, answer)))
	C.copy(env, answer, unsafe.Pointer(unsafe.SliceData(bytes)), C.jsize(len(bytes)))
	tunnel.Reply(int64(ticket), bytes)
}

func main() {}
