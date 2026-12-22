#pragma once
namespace hc {
// ProcessData passes the borrowed head reference unchanged to all three iterations.
struct HeadRef {void *info,*owner;bool failed;};
}
