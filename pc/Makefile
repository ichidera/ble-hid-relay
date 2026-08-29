CC      = gcc
TARGET  = relay_controller
SRC     = relay_controller.c

CFLAGS  = -Wall -Wextra -O2 -std=c11 \
          $(shell pkg-config --cflags x11 xtst xi)

LDFLAGS = $(shell pkg-config --libs x11 xtst xi) \
          -lpthread

.PHONY: all clean run setup

all: $(TARGET)

$(TARGET): $(SRC)
	$(CC) $(CFLAGS) -o $@ $< $(LDFLAGS)
	@echo ""
	@echo "Build OK → ./$(TARGET)"
	@echo ""

# Forward ADB port then run
run: $(TARGET)
	@echo "[setup] Forwarding ADB port..."
	adb forward tcp:47600 tcp:47600
	@echo "[setup] Starting relay controller..."
	./$(TARGET)

# Just the ADB forward step
setup:
	adb forward tcp:47600 tcp:47600
	@echo "Port forwarded. Now open ghostboard on Device A."

clean:
	rm -f $(TARGET)
