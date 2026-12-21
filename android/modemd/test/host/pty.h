/* <pty.h> on the computer the host tests run on: a Mac has openpty in <util.h>, Linux in a <pty.h> of its own. */
#ifdef __APPLE__
#include <util.h>
#else
#include_next <pty.h>
#endif
