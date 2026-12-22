#pragma once
// Minimal libc shim for the standalone CherryAVP howling module.
#include <stdint.h>
#include <stdlib.h>
typedef int avp_status_t;
#define AVP_OK 0
#define AVP_EINVAL -1
#define AVP_ENOMEM -3
#define avp_free free
#define avp_calloc calloc
